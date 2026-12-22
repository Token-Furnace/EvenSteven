#!/usr/bin/env bash
# lab-wav-verify.sh - #845 lab WAV microphone source + downlink recording
# on an owned handset (LAB BUILDS ONLY).
#
# The app side is debug-gated twice: the adb receiver exists only in the
# debug manifest and refuses non-DEBUG builds, and it only acts for a SIP
# account configured here. Steve's rule: lab audio is only armed for an
# OUTGOING call to the PBX echo test 600 (the receiver refuses a declared
# other callee / incoming direction; the engine is the call-time enforcer).
#
# Usage:
#   SERIAL=... scripts/lab-wav-verify.sh run ACCOUNT [options]
#       One-command cycle: generate a deterministic test WAV, push it, arm
#       lab audio for the echo test, optionally dial, pull the downlink
#       recording, clear, then score it.
#       Options:
#         --dial [NUMBER]   place the call with ACTION_CALL (default 600);
#                           omitted = arm only, call yourself
#         --dial-cmd CMD    place the call with your own shell command
#         --talk SECONDS    talk time before hangup (default 6)
#         --seconds N       generated source length (default 3)
#         --src FILE.wav    use a real recording instead of generating one
#         --script FILE     expected transcript text (with --transcribe)
#         --record NAME     downlink WAV name (default downlink.wav)
#         --threshold X     correlation PASS threshold (default 0.5)
#         --once            play the source once instead of looping
#         --no-score        skip correlation
#         --transcribe      run the Parakeet hook (NOT-RUN if unavailable)
#         --dry-run         print every command, touch no device
#         --keep            keep the temporary source WAV
#   SERIAL=... scripts/lab-wav-verify.sh push  LOCAL.wav [NAME.wav]
#   SERIAL=... scripts/lab-wav-verify.sh set   ACCOUNT tone.wav [--once]
#            [--callee 600] [--direction outgoing] [downlink.wav]
#   SERIAL=... scripts/lab-wav-verify.sh get   [ACCOUNT]
#   SERIAL=... scripts/lab-wav-verify.sh clear [ACCOUNT]
#   SERIAL=... scripts/lab-wav-verify.sh pull  downlink.wav [./downlink.wav]
#   SERIAL=... scripts/lab-wav-verify.sh log
#   scripts/lab-wav-verify.sh score   SRC.wav REC.wav [--threshold X]
#   scripts/lab-wav-verify.sh generate OUT.wav [--seconds N]
#   scripts/lab-wav-verify.sh selftest
#
# ACCOUNT is the SIP account UUID or its unique SIP username (the receiver
# resolves it against the provisioned accounts; anything else is refused).
# score/generate/selftest are pure python (scripts/lab-score.py) and need no
# device; run selftest after changing any scoring code.
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
PKG="${APP_PKG:-org.evensteven.phone}"
ADB="${ADB:-adb}"
LAB_DIR="${LAB_DIR:-lab-audio}"
PYTHON="${PYTHON:-python3}"
SCORE="${LAB_SCORE:-$SCRIPT_DIR/lab-score.py}"
ECHO_TEST="${ECHO_TEST:-600}"
TMP_ROOT="${LAB_TMP_ROOT:-/tmp/opencode}"
[ -d "$TMP_ROOT" ] || TMP_ROOT="${TMPDIR:-/tmp}"

adb_() {
  if [ -n "${SERIAL:-}" ]; then "$ADB" -s "$SERIAL" "$@"; else "$ADB" "$@"; fi
}

die() { echo "lab-wav-verify: $*" >&2; exit 2; }

files_dir() { echo "/data/user/0/$PKG/files"; }

require_device() { adb_ get-state >/dev/null 2>&1 || die "no adb device (set SERIAL)"; }

score_py() { "$PYTHON" "$SCORE" "$@"; }

# State for the EXIT trap of `run`: a trap fires after the function's locals
# are gone, so it must not read them.
RUN_ARMED=false
RUN_KEEP=false
RUN_WORK=""

cleanup_run() {
  local rc=$?
  trap - EXIT
  if $RUN_ARMED; then
    adb_ shell am broadcast -n "$PKG/.lab.LabAudioReceiver" -a org.evensteven.phone.LAB_CLEAR_AUDIO >/dev/null 2>&1 || true
    echo "lab-wav-verify: cleared lab audio on exit" >&2
  fi
  if ! $RUN_KEEP && [ -n "$RUN_WORK" ]; then rm -rf "$RUN_WORK"; fi
  exit "$rc"
}

# ------------------------------------------------------------------- control

cmd_push() {
  local src="${1:?push needs a local WAV}" name="${2:-$(basename "$1")}"
  [ -f "$src" ] || die "no such file: $src"
  require_device
  adb_ push "$src" "/data/local/tmp/lab-$name" >/dev/null
  adb_ shell run-as "$PKG" mkdir -p "files/$LAB_DIR"
  adb_ shell run-as "$PKG" cp "/data/local/tmp/lab-$name" "files/$LAB_DIR/$name"
  adb_ shell rm -f "/data/local/tmp/lab-$name"
  echo "$(files_dir)/$LAB_DIR/$name"
}

cmd_set() {
  local account="${1:?set needs ACCOUNT}" src="${2:?set needs the pushed source WAV name}"; shift 2
  local loop=true record="" callee="" direction=""
  while [ $# -gt 0 ]; do
    case "$1" in
      --loop) loop=true ;;
      --once) loop=false ;;
      --callee) callee="${2:?--callee needs a number}"; shift ;;
      --direction) direction="${2:?--direction needs outgoing|incoming}"; shift ;;
      -*) die "set: unknown option $1" ;;
      *) record="$1" ;;
    esac
    shift
  done
  require_device
  adb_ logcat -c || true
  local args=(-a org.evensteven.phone.LAB_SET_AUDIO
    --es account_id "$account"
    --es src_path "$(files_dir)/$LAB_DIR/$src"
    --ez loop "$loop")
  if [ -n "$record" ]; then args+=(--es record_path "$(files_dir)/$LAB_DIR/$record"); fi
  if [ -n "$callee" ]; then args+=(--es callee "$callee"); fi
  if [ -n "$direction" ]; then args+=(--es direction "$direction"); fi
  # Naming the component delivers on every version; the package name alone
  # was not enough on the Android 13 S20 (#845).
  adb_ shell am broadcast -n "$PKG/.lab.LabAudioReceiver" "${args[@]}" >/dev/null
  wait_ack
}

cmd_clear() {
  local account="${1:-}"
  require_device
  adb_ logcat -c || true
  if [ -n "$account" ]; then
    adb_ shell am broadcast -n "$PKG/.lab.LabAudioReceiver" -a org.evensteven.phone.LAB_CLEAR_AUDIO --es account_id "$account" >/dev/null
  else
    adb_ shell am broadcast -n "$PKG/.lab.LabAudioReceiver" -a org.evensteven.phone.LAB_CLEAR_AUDIO >/dev/null
  fi
  wait_ack
}

cmd_get() {
  local account="${1:-}"
  require_device
  adb_ logcat -c || true
  if [ -n "$account" ]; then
    adb_ shell am broadcast -n "$PKG/.lab.LabAudioReceiver" -a org.evensteven.phone.LAB_GET_AUDIO --es account_id "$account" >/dev/null
  else
    adb_ shell am broadcast -n "$PKG/.lab.LabAudioReceiver" -a org.evensteven.phone.LAB_GET_AUDIO >/dev/null
  fi
  wait_ack
}

# One bounded wait for the receiver's ack line; no polling loop.
# The logcat process is long-lived, so under pipefail its status must not
# decide the result: capture the matched line and test that instead.
# Returns 2 instead of exiting, so a best-effort caller (clear) can go on,
# and a receiver refusal (accepted=false) is a failure, not a success.
wait_ack() {
  local serial_args=()
  [ -n "${SERIAL:-}" ] && serial_args=(-s "$SERIAL")
  local line
  line=$(timeout 10 "$ADB" "${serial_args[@]}" logcat -s EvenStevenLabAudio 2>/dev/null \
    | grep -m1 "lab_audio_cmd" || true)
  if [ -z "$line" ]; then
    echo "lab-wav-verify: no lab_audio_cmd ack within 10 s" >&2
    return 2
  fi
  echo "$line"
  case "$line" in
    *accepted=false*)
      echo "lab-wav-verify: receiver refused: $line" >&2
      return 2 ;;
  esac
  return 0
}

cmd_pull() {
  local name="${1:?pull needs the recorded WAV name}" dest="${2:-./$1}"
  require_device
  # Pull to a temp name first: a failed adb must not truncate an existing file.
  local tmp="${dest}.part"
  if ! adb_ exec-out run-as "$PKG" cat "files/$LAB_DIR/$name" > "$tmp"; then
    rm -f "$tmp"
    die "pull failed: $name"
  fi
  if [ ! -s "$tmp" ]; then
    rm -f "$tmp"
    die "pulled file is empty: $name"
  fi
  mv "$tmp" "$dest"
  echo "$dest"
}

cmd_log() {
  require_device
  adb_ logcat -d -s EvenStevenLabAudio EvenStevenSip | grep -E "lab_audio" || true
}

# ---------------------------------------------------------------- one shot

cmd_run() {
  local account="" dial="" dial_cmd="" talk=6 seconds=3 record="downlink.wav"
  local src="" script_file="" transcribe=false do_score=true threshold=0.5
  local dry=false keep=false once=false
  while [ $# -gt 0 ]; do
    case "$1" in
      --dial)
        if [ $# -ge 2 ] && [ "${2#-}" = "$2" ]; then dial="$2"; shift; else dial="$ECHO_TEST"; fi ;;
      --dial-cmd) dial_cmd="${2:?--dial-cmd needs a command}"; shift ;;
      --talk) talk="${2:?--talk needs seconds}"; shift ;;
      --seconds) seconds="${2:?--seconds needs a number}"; shift ;;
      --src) src="${2:?--src needs a WAV}"; shift ;;
      --script) script_file="${2:?--script needs a text file}"; shift ;;
      --record) record="${2:?--record needs a name}"; shift ;;
      --threshold) threshold="${2:?--threshold needs a number}"; shift ;;
      --once) once=true ;;
      --no-score) do_score=false ;;
      --transcribe) transcribe=true ;;
      --dry-run) dry=true ;;
      --keep) keep=true ;;
      -*) die "run: unknown option $1" ;;
      *) [ -z "$account" ] || die "run: unexpected argument $1"; account="$1" ;;
    esac
    shift
  done
  [ -n "$account" ] || die "run needs ACCOUNT (SIP account UUID or unique SIP username)"
  if [ -n "$dial_cmd" ]; then dial="${dial:-$ECHO_TEST}"; fi

  local work source_wav src_name device_src device_rec loop=true callee
  work=$(mktemp -d "$TMP_ROOT/lab-wav.XXXXXX")
  # Trap at once: every failure below (bad --src, no device, bad --seconds)
  # must not leak the work dir.
  RUN_KEEP=$keep
  RUN_WORK="$work"
  trap cleanup_run EXIT
  if [ -n "$src" ]; then
    [ -f "$src" ] || die "no such source WAV: $src"
    source_wav="$src"
  else
    source_wav="$work/source.wav"
    score_py generate "$source_wav" --seconds "$seconds" >/dev/null
  fi
  if $once; then loop=false; fi
  src_name=$(basename "$source_wav")
  device_src="$(files_dir)/$LAB_DIR/$src_name"
  device_rec="$(files_dir)/$LAB_DIR/$record"
  callee="${dial:-$ECHO_TEST}"

  if $dry; then
    echo "lab-wav-verify run (dry-run): account=$account source=$source_wav"
    echo "  adb push $source_wav /data/local/tmp/lab-$src_name"
    echo "  adb shell run-as $PKG mkdir -p files/$LAB_DIR"
    echo "  adb shell run-as $PKG cp /data/local/tmp/lab-$src_name files/$LAB_DIR/$src_name"
    echo "  adb shell rm -f /data/local/tmp/lab-$src_name"
    echo "  adb shell am broadcast -n $PKG/.lab.LabAudioReceiver -a org.evensteven.phone.LAB_SET_AUDIO --es account_id $account --es src_path $device_src --ez loop $loop --es record_path $device_rec --es callee $callee --es direction outgoing"
    if [ -n "$dial" ] || [ -n "$dial_cmd" ]; then
      echo "  ${dial_cmd:-adb shell am start -a android.intent.action.CALL -d tel:$dial -c android.intent.category.DEFAULT $PKG}"
      echo "  sleep $talk"
      echo "  adb shell input keyevent KEYCODE_ENDCALL"
      echo "  sleep 2"
      echo "  adb exec-out run-as $PKG cat files/$LAB_DIR/$record > ./$record"
    fi
    echo "  adb shell am broadcast -n $PKG/.lab.LabAudioReceiver -a org.evensteven.phone.LAB_CLEAR_AUDIO"
    if $do_score; then
      echo "  $PYTHON $SCORE correlate $source_wav ./$record --threshold $threshold"
    fi
    if $transcribe; then
      echo "  $PYTHON $SCORE transcribe ./$record${script_file:+ --script $script_file}"
    fi
    echo "  [dry-run] no device command was executed"
    if ! $keep; then rm -rf "$work"; fi
    return 0
  fi

  require_device
  RUN_ARMED=false

  cmd_push "$source_wav" "$src_name"
  local set_args=("$account" "$src_name" --callee "$callee" --direction outgoing "$record")
  if $once; then set_args+=(--once); fi
  cmd_set "${set_args[@]}"
  RUN_ARMED=true

  if [ -z "$dial" ] && [ -z "$dial_cmd" ]; then
    # Leave it armed on purpose: the call happens outside this command.
    RUN_ARMED=false
    RUN_KEEP=true
    echo "armed for $account; place the OUTGOING call to $ECHO_TEST, hang up, then:"
    echo "  SERIAL=... $0 pull $record && SERIAL=... $0 clear $account"
    echo "  source kept at $source_wav"
    return 0
  fi

  if [ -n "$dial_cmd" ]; then
    echo "+ $dial_cmd"
    eval "$dial_cmd"
  else
    adb_ shell am start -a android.intent.action.CALL -d "tel:$dial" -c android.intent.category.DEFAULT "$PKG" >/dev/null
  fi
  echo "call to $dial placed; talking ${talk}s"
  sleep "$talk"
  adb_ shell input keyevent KEYCODE_ENDCALL >/dev/null 2>&1 || true
  sleep 2

  cmd_pull "$record" "./$record"
  RUN_ARMED=false
  cmd_clear "$account" || true

  local rc=0
  if $do_score; then
    score_py correlate "$source_wav" "./$record" --threshold "$threshold" || rc=$?
  fi
  if $transcribe; then
    local tr_args=(transcribe "./$record")
    [ -n "$script_file" ] && tr_args+=(--script "$script_file")
    score_py "${tr_args[@]}" || true
  fi
  return "$rc"
}

# --------------------------------------------------------------------- main

case "${1:-}" in
  run) shift; cmd_run "$@" ;;
  push) shift; cmd_push "$@" ;;
  set) shift; cmd_set "$@" ;;
  get) shift; cmd_get "$@" ;;
  clear) shift; cmd_clear "$@" ;;
  pull) shift; cmd_pull "$@" ;;
  log) cmd_log ;;
  score|correlate) shift; score_py correlate "$@" ;;
  generate) shift; score_py generate "$@" ;;
  transcribe) shift; score_py transcribe "$@" ;;
  selftest) score_py selftest ;;
  -h|--help|help) sed -n '2,48p' "$0" ;;
  *) die "unknown command '${1:-}' (run|push|set|get|clear|pull|log|score|generate|transcribe|selftest)" ;;
esac
