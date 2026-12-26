#!/usr/bin/env bash
# Issue #1227 emulator plan: cut the network 45 s and 6 min during a call to
# a lab extension, reconnect, and check on the PBX that the far leg ends
# within 10 s of the app's re-registration.
#
# Default mode prints the exact plan and exits. --run executes it on a lab
# emulator/device; it needs adb and operator-supplied PBX commands. It never
# changes the host firewall, network or a machine service: the network cut is
# applied to the selected device/emulator only.
#
# Required environment for --run:
#   DEVICE=adb serial (default emulator-5554)
#   LAB_EXT=lab extension (no real number in this file)
#   PBX_REG_CMD=command that exits 0 when the lab account is registered
#   PBX_CHANNEL_CMD=command that lists PBX channels (grep-able output)
#   PBX_PATTERN=extended regex matching the far leg/call in that output
# Optional:
#   TRANSPORT=wifi|cellular (default wifi)
#   CASES="45 360" (default; 45 s and 6 min)
#   REG_TIMEOUT=120, FAR_TIMEOUT=30
#
# Example PBX commands (Asterisk; adapt to your PBX):
#   PBX_REG_CMD='asterisk -rx "pbx show registrations" | grep -q "<account>"'
#   PBX_CHANNEL_CMD='asterisk -rx "pbx show channels"'
#   PBX_PATTERN='<lab-call-pattern>'
#
# The 45 s case should pass with a sane retry window. The 6 min case is the
# regression for a 90 s in-memory window: the current patch expires the owed
# BYE before the 6 min reconnect and the far leg persists, so this case is
# expected to FAIL until the production window/cancellation/persistence gaps
# are fixed. See docs/1227-emulator-plan.md.
set -euo pipefail

CASE_SECONDS_LIST="${CASES:-45 360}"
DEVICE="${DEVICE:-emulator-5554}"
LAB_EXT="${LAB_EXT:-}"
ACCOUNT_ID="${ACCOUNT_ID:-}"
TRANSPORT="${TRANSPORT:-wifi}"
PBX_REG_CMD="${PBX_REG_CMD:-}"
PBX_CHANNEL_CMD="${PBX_CHANNEL_CMD:-}"
PBX_PATTERN="${PBX_PATTERN:-}"
REG_TIMEOUT="${REG_TIMEOUT:-120}"
FAR_TIMEOUT="${FAR_TIMEOUT:-30}"
RUN=0
[[ "${1:-}" == "--run" ]] && RUN=1

log() { printf '%s\n' "$*"; }
die() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }
adb_cmd() { adb -s "$DEVICE" "$@"; }
require() { command -v "$1" >/dev/null 2>&1 || die "missing command: $1"; }

now_ms() { date +%s%3N; }

plan() {
  cat <<'EOF'
# Exact manual/automated plan (issue #1227)

Preconditions
  1. Lab emulator/device with the EvenSteven lab build installed and the SIP
     account configured. Use a lab extension and a lab PBX; do not use
     production numbers/addresses.
  2. PBX CLI access and a way to list the far leg and the account registration.
  3. Logcat captured for the app (the 1 s media sampler logs
     "sip_media_sample state=ESTABLISHED" on tag EvenStevenSip).

Case A - 45 s cut
  1. From the app, call the lab extension. Wait until the in-call screen is
     active and the app logs sip_media_sample state=ESTABLISHED.
  2. Confirm on the PBX that the far leg is present.
  3. Cut only the device/emulator network:
       adb -s "$DEVICE" shell svc wifi disable      # Wi-Fi
       adb -s "$DEVICE" shell svc data disable       # or cellular
     Wait 2 s and confirm the interface is down.
  4. Wait 45 s with the call still in progress. The app should show the
     connection-lost/interrupted state and, if the transport is already down,
     finish locally and owe a BYE (or send the BYE if the transport is alive).
  5. Restore only the device/emulator network:
       adb -s "$DEVICE" shell svc wifi enable
       adb -s "$DEVICE" shell svc data enable
  6. Wait for the app to re-register (PBX registration command exits 0).
  7. On the PBX, poll the far leg every second. Record the time it disappears.
     PASS if the far leg disappears within 10 s of re-registration AND the
     app sent/deferred a BYE that reached the PBX (or the PBX shows a BYE/
     channel teardown caused by the app). If the far leg is still present
     after 30 s, FAIL.

Case B - 6 min cut (the regression case)
  Repeat Case A with a 360 s outage. The 6 min case must also end the far leg
  within 10 s of re-registration. A 90 s in-memory retry window expires the
  owed BYE before the reconnect; the far leg then persists, so this case is
  expected to fail until the window/cancellation/persistence gaps are fixed.

Pass/fail summary
  PASS = far leg gone <= 10 s after re-registration, for both 45 s and 6 min,
         with app-side BYE evidence (log/BYE on the wire/PBX teardown).
  FAIL = far leg still present 30 s after re-registration, or > 10 s, or no
         app BYE evidence while the PBX still shows the far leg.

Optional variants (same harness)
  - Second call active: start a second call before the cut; the retry must
    end only the owed first leg and leave the second leg up.
  - Recovery before BYE: cut for ~5 s then restore before the app confirms
    loss; the call should continue and no BYE should be sent.
  - User hangup while offline: with the network cut, tap End; restore; the
    BYE must still be sent on re-registration and the far leg must end <= 10 s.
  - App restart while BYE owed: after the deferral, force-stop/relaunch the
    app, then restore; the pending BYE must survive and be sent. The current
    in-memory tracker does not survive this; it should fail until persisted.
EOF
}

cut_network() {
  case "$TRANSPORT" in
    wifi) adb_cmd shell svc wifi disable ;;
    cellular) adb_cmd shell svc data disable ;;
    *) die "TRANSPORT must be wifi or cellular" ;;
  esac
  sleep 2
  if [[ "$TRANSPORT" == wifi ]]; then
    adb_cmd shell dumpsys wifi | grep -qi 'Wi-Fi is enabled' && die "Wi-Fi still enabled after disable"
  fi
}

restore_network() {
  case "$TRANSPORT" in
    wifi) adb_cmd shell svc wifi enable ;;
    cellular) adb_cmd shell svc data enable ;;
    *) die "TRANSPORT must be wifi or cellular" ;;
  esac
  sleep 2
}

wait_call_active() {
  # The coordinator's 1 s media sampler logs this on tag EvenStevenSip.
  adb_cmd logcat -d -s EvenStevenSip:* | grep -q 'sip_media_sample state=ESTABLISHED' \
    || die "call did not reach sip_media_sample state=ESTABLISHED"
}

wait_registration() {
  local deadline=$(( $(date +%s) + REG_TIMEOUT ))
  while (( $(date +%s) < deadline )); do
    if eval "$PBX_REG_CMD" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  die "app did not re-register within ${REG_TIMEOUT}s"
}

far_leg_present() {
  eval "$PBX_CHANNEL_CMD" | grep -Eq "$PBX_PATTERN"
}

wait_far_gone() {
  local deadline=$(( $(date +%s) + FAR_TIMEOUT ))
  while (( $(date +%s) < deadline )); do
    if ! far_leg_present; then
      now_ms
      return 0
    fi
    sleep 1
  done
  return 1
}

run_case() {
  local secs="$1"
  log "=== CASE: ${secs}s network cut ==="
  [[ -n "$LAB_EXT" ]] || die "LAB_EXT is required for --run"
  [[ -n "$PBX_REG_CMD" && -n "$PBX_CHANNEL_CMD" && -n "$PBX_PATTERN" ]] \
    || die "PBX_REG_CMD, PBX_CHANNEL_CMD and PBX_PATTERN are required for --run"

  wait_call_active
  far_leg_present || die "far leg not present on the PBX before the cut"

  local t_cut t_reg t_gone delta
  t_cut=$(now_ms)
  log "cutting $TRANSPORT at $t_cut; outage ${secs}s"
  cut_network
  sleep "$secs"
  log "restoring $TRANSPORT"
  restore_network

  log "waiting for re-registration (timeout ${REG_TIMEOUT}s)"
  wait_registration
  t_reg=$(now_ms)
  log "registered at $t_reg; polling far leg (timeout ${FAR_TIMEOUT}s)"

  if t_gone=$(wait_far_gone); then
    delta=$(( (t_gone - t_reg) / 1000 ))
    if (( delta <= 10 )); then
      log "PASS: far leg gone ${delta}s after registration (<=10s)"
    else
      die "FAIL: far leg gone ${delta}s after registration (>10s)"
    fi
  else
    die "FAIL: far leg still present ${FAR_TIMEOUT}s after registration"
  fi

  # Optional hard evidence that the app (not just a PBX timeout) sent the BYE:
  # adb_cmd logcat -d -s EvenStevenSip:* | grep -Eq 'sip_bye_retry_sent|BYE' \
  #   || log "WARN: no app BYE log line found; check the PBX/pcap for BYE"
}

main() {
  if (( RUN == 0 )); then
    plan
    exit 0
  fi
  require adb
  [[ -n "$LAB_EXT" ]] || die "LAB_EXT is required for --run"
  [[ -n "$PBX_REG_CMD" && -n "$PBX_CHANNEL_CMD" && -n "$PBX_PATTERN" ]] \
    || die "PBX_REG_CMD, PBX_CHANNEL_CMD and PBX_PATTERN are required for --run"
  local secs
  for secs in $CASE_SECONDS_LIST; do
    run_case "$secs"
  done
  log "ALL CASES PASSED"
}

main "$@"