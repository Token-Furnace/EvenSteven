#!/usr/bin/env bash
# lab-wav-verify.sh - #845 lab WAV microphone source + downlink recording
# on an owned handset (LAB BUILDS ONLY).
#
# The app side is debug-gated twice: the adb receiver exists only in the
# debug manifest and refuses non-DEBUG builds, and it only acts for a SIP
# account configured here. This script never dials: place the call yourself
# (for example the S20 to the lab PBX echo test 600) so no handset is ever
# rung by a harness.
#
# Usage:
#   SERIAL=... scripts/lab-wav-verify.sh push  LOCAL.wav [NAME.wav]
#   SERIAL=... scripts/lab-wav-verify.sh set   ACCOUNT tone.wav [--once] [downlink.wav]
#   SERIAL=... scripts/lab-wav-verify.sh clear [ACCOUNT]
#   SERIAL=... scripts/lab-wav-verify.sh pull  downlink.wav [./downlink.wav]
#   SERIAL=... scripts/lab-wav-verify.sh log
#   scripts/lab-wav-verify.sh correlate tone.wav downlink.wav
#
# ACCOUNT is the SIP account UUID or its unique SIP username (the receiver
# resolves it against the provisioned accounts; anything else is refused).
# correlate is pure python and needs no device.
set -euo pipefail

PKG="${APP_PKG:-org.evensteven.phone}"
ADB="${ADB:-adb}"
LAB_DIR="${LAB_DIR:-lab-audio}"

adb_() {
  if [ -n "${SERIAL:-}" ]; then "$ADB" -s "$SERIAL" "$@"; else "$ADB" "$@"; fi
}

die() { echo "lab-wav-verify: $*" >&2; exit 2; }

files_dir() { echo "/data/user/0/$PKG/files"; }

cmd_push() {
  local src="${1:?push needs a local WAV}" name="${2:-$(basename "$1")}"
  [ -f "$src" ] || die "no such file: $src"
  adb_ push "$src" "/data/local/tmp/lab-$name" >/dev/null
  adb_ shell run-as "$PKG" mkdir -p "files/$LAB_DIR"
  adb_ shell run-as "$PKG" cp "/data/local/tmp/lab-$name" "files/$LAB_DIR/$name"
  adb_ shell rm -f "/data/local/tmp/lab-$name"
  echo "$(files_dir)/$LAB_DIR/$name"
}

cmd_set() {
  local account="${1:?set needs ACCOUNT}" src="${2:?set needs the pushed source WAV name}"; shift 2
  local loop=true record=""
  while [ $# -gt 0 ]; do
    case "$1" in
      --loop) loop=true ;;
      --once) loop=false ;;
      *) record="$1" ;;
    esac
    shift
  done
  adb_ logcat -c || true
  adb_ shell am broadcast -a org.evensteven.phone.LAB_SET_AUDIO \
    --es account_id "$account" \
    --es src_path "$(files_dir)/$LAB_DIR/$src" \
    --ez loop "$loop" \
    ${record:+--es record_path "$(files_dir)/$LAB_DIR/$record"} >/dev/null
  wait_ack
}

cmd_clear() {
  local account="${1:-}"
  adb_ logcat -c || true
  if [ -n "$account" ]; then
    adb_ shell am broadcast -a org.evensteven.phone.LAB_CLEAR_AUDIO --es account_id "$account" >/dev/null
  else
    adb_ shell am broadcast -a org.evensteven.phone.LAB_CLEAR_AUDIO >/dev/null
  fi
  wait_ack
}

# One bounded wait for the receiver's ack line; no polling loop.
wait_ack() {
  local serial_args=()
  [ -n "${SERIAL:-}" ] && serial_args=(-s "$SERIAL")
  timeout 10 "$ADB" "${serial_args[@]}" logcat -s EvenStevenLabAudio 2>/dev/null \
    | grep -m1 "lab_audio_cmd" || die "no lab_audio_cmd ack within 10 s"
}

cmd_pull() {
  local name="${1:?pull needs the recorded WAV name}" dest="${2:-./$1}"
  adb_ exec-out run-as "$PKG" cat "files/$LAB_DIR/$name" > "$dest"
  [ -s "$dest" ] || die "pulled file is empty: $dest"
  echo "$dest"
}

cmd_log() {
  adb_ logcat -d -s EvenStevenLabAudio EvenStevenSip | grep -E "lab_audio" || true
}

cmd_correlate() {
  local src="${1:?correlate needs the source WAV}" rec="${2:?correlate needs the recorded WAV}"
  python3 - "$src" "$rec" <<'PY'
import sys, wave, struct, math

def envelope(path, win_s=0.01):
    with wave.open(path, 'rb') as w:
        rate, ch, width, frames = w.getframerate(), w.getnchannels(), w.getsampwidth(), w.getnframes()
        raw = w.readframes(frames)
    if width == 1:
        samples = [b - 128 for b in raw]
    elif width == 2:
        samples = struct.unpack('<%dh' % (len(raw) // 2), raw)
    else:
        raise SystemExit('only 8/16-bit PCM is scored: %s' % path)
    if ch > 1:
        samples = [sum(samples[i:i + ch]) / ch for i in range(0, len(samples), ch)]
    win = max(1, int(rate * win_s))
    env = []
    for i in range(0, len(samples) - win + 1, win):
        block = samples[i:i + win]
        env.append(math.sqrt(sum(x * x for x in block) / win))
    return env, rate

def corr(a, b, max_lag):
    best, best_lag = -1.0, 0
    for lag in range(0, min(max_lag, len(b))):
        n = min(len(a), len(b) - lag)
        if n < 5:
            break
        xa, xb = a[:n], b[lag:lag + n]
        ma, mb = sum(xa) / n, sum(xb) / n
        ca = [v - ma for v in xa]; cb = [v - mb for v in xb]
        na = math.sqrt(sum(v * v for v in ca)); nb = math.sqrt(sum(v * v for v in cb))
        if na == 0 or nb == 0:
            continue
        score = sum(p * q for p, q in zip(ca, cb)) / (na * nb)
        if score > best:
            best, best_lag = score, lag
    return best, best_lag

src, src_rate = envelope(sys.argv[1])
rec, rec_rate = envelope(sys.argv[2])
if src_rate != rec_rate:
    raise SystemExit('sample rates differ (%d vs %d): resample first' % (src_rate, rec_rate))
score, lag = corr(src, rec, max_lag=int(3 / 0.01))
print('correlation=%.3f lag_ms=%d src_windows=%d rec_windows=%d' % (score, lag * 10, len(src), len(rec)))
sys.exit(0 if score >= 0.5 else 1)
PY
}

case "${1:-}" in
  push) shift; cmd_push "$@" ;;
  set) shift; cmd_set "$@" ;;
  clear) shift; cmd_clear "$@" ;;
  pull) shift; cmd_pull "$@" ;;
  log) cmd_log ;;
  correlate) shift; cmd_correlate "$@" ;;
  -h|--help|help) sed -n '2,26p' "$0" ;;
  *) die "unknown command '${1:-}' (push|set|clear|pull|log|correlate)" ;;
esac
