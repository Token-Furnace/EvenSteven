#!/usr/bin/env bash
# clock_matrix.sh -- wrong-clock matrix runner prototype for EvenSteven #598.
#
# Applies clock offsets to an emulator (adb root + `adb shell date
# MMDDhhmmYYYY.ss`), runs a list of probe checks per offset cell, restores the
# originally-saved epoch after every cell, and writes a matrix JSON + markdown
# report (target x offset x check). Exit: 0 = no red, 1 = red>0, 2 = prereq /
# safety (restore) failure. "Red" = FAIL or ERROR.
#
# Design notes / safety contract (see FINDINGS.md for the full rationale):
#   * Original epoch is saved once (`adb shell date +%s`) before any change.
#     Every cell target is derived absolutely from that saved epoch
#     (target = original + offset), never cumulatively from the previous cell.
#   * Restore after EVERY cell is verified by reading the device epoch back
#     and comparing with the expected original time (original + host elapsed).
#     If restore/readback fails the whole run ABORTS (exit 2): the runner
#     never proceeds to the next cell on a clock it could not restore. A
#     trap on EXIT/INT/TERM attempts a restore whenever the clock was left
#     moved. The exact manual restore command is always printed on abort.
#   * auto_time / auto_time_zone are saved and disabled (best effort) so NTP
#     does not fight the offsets mid-run, and restored at the end.
#   * `-1year` is a fixed 365*86400s (deterministic, stdlib-friendly); the
#     lead may prefer a calendar year. `+1day` is 86400s.
#   * Epoch <-> MMDDhhmmYYYY.ss conversion is done by host python3 in the
#     device timezone (`getprop persist.sys.timezone`, default UTC) because
#     `adb shell date <fmt>` interprets the value in device local time.
#   * Probes are STUBS with honest verdicts: PASS means "probe executed and
#     observed no hard-error signature", not a #598 acceptance verdict. The
#     lead wires real expectations / hooks (see CLOCK_MATRIX_*_CMD below).
#
# Requires: bash, adb (real or fake), python3 stdlib. `timeout` (coreutils)
# is used when present to bound probes; otherwise probes run unbounded.
#
# Usage: clock_matrix.sh --serial emulator-5554 --apk /path/to/es.apk \
#            [--fake-adb PATH] [--es-remote-bin PATH] [--out-dir DIR] ...
#        clock_matrix.sh emulator-5554 --apk ...        (positional serial)
#
# Fake mode: --fake-adb PATH sets the adb binary to PATH (a fake adb script,
# see tests/fake-adb.sh). FAKE_ADB_STATE_DIR defaults, in fake mode only, to
# <out-dir>/fake-adb-state when unset, so the fake's date-set log persists as
# run evidence next to matrix.json.

set -u
set -o pipefail

PROG=clock_matrix

# ---- defaults -------------------------------------------------------------
SERIAL=""
ADB_BIN=""
FAKE_ADB=""
APK=""
PACKAGE="org.evensteven.phone"
ES_REMOTE_BIN="${ES_REMOTE_BIN:-es-remote}"
OUT_DIR="clock-matrix-results"
BOOT_TIMEOUT=180
CHECK_TIMEOUT=20
RESTORE_TOLERANCE=30
OFFSETS="0 141 -141 600 86400 -31536000"
OFFSET_LABELS="0 +141s -141s +600s +1day -1year"
CHECKS="sip-register tls-probe remote-ping timer-probe"
MIDJUMP_OFFSET=600
MIDJUMP_LABEL="midcall+600s"
NO_INSTALL=0
START_HOST_EPOCH="$(date +%s)"
ORIGINAL_EPOCH=""
DEVICE_TZ="UTC"
NEEDS_RESTORE=0
CLOCK_TOUCHED=0
RESTORE_VERIFIED="not-applicable"
ABORT_REASON=""
ROWS_FILE=""
RUN_LOG=""

log() { printf '%s %s\n' "$PROG" "$*" | tee -a "$RUN_LOG" 2>/dev/null || printf '%s %s\n' "$PROG" "$*"; }
warn() { printf '%s WARN: %s\n' "$PROG" "$*" | tee -a "$RUN_LOG" 2>/dev/null || printf '%s WARN: %s\n' "$PROG" "$*"; }

usage() {
  cat <<'EOF'
Usage: clock_matrix.sh --serial SERIAL [--apk APK] [options]
       clock_matrix.sh SERIAL [--apk APK] [options]

Wrong-clock matrix runner prototype (#598). Applies offsets via
`adb shell date MMDDhhmmYYYY.ss` (after `adb root`), runs probe checks per
cell, restores the saved original epoch after every cell (verified by
readback; abort exit 2 if restore fails), writes matrix.json + matrix.md.

Required:
  --serial SERIAL        emulator serial (or positional arg)

Options:
  --apk PATH             EvenSteven APK; installed with `adb install -r`
                         if the package is not already installed
  --package PKG          package name (default org.evensteven.phone)
  --adb PATH             adb binary (default: $ADB or `adb` on PATH)
  --fake-adb PATH        use PATH as the adb binary (fake-adb test mode)
  --es-remote-bin PATH   es-remote binary for remote-ping (default: es-remote)
  --out-dir DIR          results dir (default clock-matrix-results)
  --boot-timeout S       boot_completed poll timeout (default 180)
  --check-timeout S      per-probe timeout in seconds (default 20)
  --restore-tolerance S  readback tolerance in seconds (default 30; keep
                         below the smallest |offset|, 141)
  --offsets "N ..."      offsets in seconds (default "141 -141 600 86400 -31536000")
  --offset-labels "L..." labels matching --offsets (optional)
  --checks "C ..."       probes: sip-register tls-probe remote-ping timer-probe
  --midjump-offset S     mid-call jump offset in seconds (default 600)
  --no-install           never install; prereq fails if package absent
  -h, --help             this help

Hooks (env, stub wiring points for the lead; default stubs are used unset):
  CLOCK_MATRIX_START_CALL_CMD  run at mid-call cell start (call setup)
  CLOCK_MATRIX_END_CALL_CMD    run at mid-call cell end (call teardown)
  CLOCK_MATRIX_JUMP_CMD        run instead of the default jump_now date-set
                               (lead's real mid-call jump, e.g. via es-remote)

Exit codes: 0 = all PASS (red=0) | 1 = red count > 0 (FAIL/ERROR present)
            2 = prereq or restore/safety failure (matrix may be partial)

Outputs: <out-dir>/matrix.json  <out-dir>/matrix.md  <out-dir>/run.log
         <out-dir>/fake-adb-state/  (fake mode only, if FAKE_ADB_STATE_DIR unset)
EOF
}

# ---- arg parsing ----------------------------------------------------------
while [ $# -gt 0 ]; do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    --serial) [ $# -ge 2 ] || { echo "$PROG: --serial needs a value" >&2; exit 2; }; SERIAL="$2"; shift 2 ;;
    --serial=*) SERIAL="${1#--serial=}"; shift ;;
    --apk) [ $# -ge 2 ] || { echo "$PROG: --apk needs a value" >&2; exit 2; }; APK="$2"; shift 2 ;;
    --apk=*) APK="${1#--apk=}"; shift ;;
    --package) [ $# -ge 2 ] || { echo "$PROG: --package needs a value" >&2; exit 2; }; PACKAGE="$2"; shift 2 ;;
    --package=*) PACKAGE="${1#--package=}"; shift ;;
    --adb) [ $# -ge 2 ] || { echo "$PROG: --adb needs a value" >&2; exit 2; }; ADB_BIN="$2"; shift 2 ;;
    --adb=*) ADB_BIN="${1#--adb=}"; shift ;;
    --fake-adb) [ $# -ge 2 ] || { echo "$PROG: --fake-adb needs a value" >&2; exit 2; }; FAKE_ADB="$2"; shift 2 ;;
    --fake-adb=*) FAKE_ADB="${1#--fake-adb=}"; shift ;;
    --es-remote-bin) [ $# -ge 2 ] || { echo "$PROG: --es-remote-bin needs a value" >&2; exit 2; }; ES_REMOTE_BIN="$2"; shift 2 ;;
    --es-remote-bin=*) ES_REMOTE_BIN="${1#--es-remote-bin=}"; shift ;;
    --out-dir) [ $# -ge 2 ] || { echo "$PROG: --out-dir needs a value" >&2; exit 2; }; OUT_DIR="$2"; shift 2 ;;
    --out-dir=*) OUT_DIR="${1#--out-dir=}"; shift ;;
    --boot-timeout) [ $# -ge 2 ] || { echo "$PROG: --boot-timeout needs a value" >&2; exit 2; }; BOOT_TIMEOUT="$2"; shift 2 ;;
    --boot-timeout=*) BOOT_TIMEOUT="${1#--boot-timeout=}"; shift ;;
    --check-timeout) [ $# -ge 2 ] || { echo "$PROG: --check-timeout needs a value" >&2; exit 2; }; CHECK_TIMEOUT="$2"; shift 2 ;;
    --check-timeout=*) CHECK_TIMEOUT="${1#--check-timeout=}"; shift ;;
    --restore-tolerance) [ $# -ge 2 ] || { echo "$PROG: --restore-tolerance needs a value" >&2; exit 2; }; RESTORE_TOLERANCE="$2"; shift 2 ;;
    --restore-tolerance=*) RESTORE_TOLERANCE="${1#--restore-tolerance=}"; shift ;;
    --offsets) [ $# -ge 2 ] || { echo "$PROG: --offsets needs a value" >&2; exit 2; }; OFFSETS="$2"; shift 2 ;;
    --offsets=*) OFFSETS="${1#--offsets=}"; shift ;;
    --offset-labels) [ $# -ge 2 ] || { echo "$PROG: --offset-labels needs a value" >&2; exit 2; }; OFFSET_LABELS="$2"; shift 2 ;;
    --offset-labels=*) OFFSET_LABELS="${1#--offset-labels=}"; shift ;;
    --checks) [ $# -ge 2 ] || { echo "$PROG: --checks needs a value" >&2; exit 2; }; CHECKS="$2"; shift 2 ;;
    --checks=*) CHECKS="${1#--checks=}"; shift ;;
    --midjump-offset) [ $# -ge 2 ] || { echo "$PROG: --midjump-offset needs a value" >&2; exit 2; }; MIDJUMP_OFFSET="$2"; shift 2 ;;
    --midjump-offset=*) MIDJUMP_OFFSET="${1#--midjump-offset=}"; shift ;;
    --no-install) NO_INSTALL=1; shift ;;
    --*) echo "$PROG: unknown option: $1" >&2; usage >&2; exit 2 ;;
    *) if [ -z "$SERIAL" ]; then SERIAL="$1"; shift; else echo "$PROG: unexpected argument: $1" >&2; exit 2; fi ;;
  esac
done

mkdir -p "$OUT_DIR"
ROWS_FILE="$OUT_DIR/.rows.jsonl"
RUN_LOG="$OUT_DIR/run.log"
: > "$ROWS_FILE" 2>/dev/null || { echo "$PROG: cannot write to --out-dir $OUT_DIR" >&2; exit 2; }
: > "$RUN_LOG" 2>/dev/null || true

if [ -n "$FAKE_ADB" ]; then
  ADB_BIN="$FAKE_ADB"
  if [ -z "${FAKE_ADB_STATE_DIR:-}" ]; then
    FAKE_ADB_STATE_DIR="$OUT_DIR/fake-adb-state"
    export FAKE_ADB_STATE_DIR
  fi
elif [ -z "$ADB_BIN" ]; then
  ADB_BIN="${ADB:-adb}"
  case "$ADB_BIN" in */*) export PATH="$(dirname "$(realpath "$ADB_BIN" 2>/dev/null || echo "$ADB_BIN")"):$PATH" ;; esac
fi

# labels must align with offsets; if user overrode offsets without labels,
# fall back to "+<n>s" labels for every entry.
labels_for_offsets() {
  # echoes whitespace-separated labels aligned with $OFFSETS
  python3 - "$OFFSETS" "$OFFSET_LABELS" <<'PY'
import sys
offs = sys.argv[1].split()
labs = sys.argv[2].split()
out = []
for i, o in enumerate(offs):
    if i < len(labs):
        out.append(labs[i])
    else:
        n = int(o)
        out.append(f"{n:+d}s")
print(" ".join(out))
PY
}

# ---- python helpers: epoch <-> MMDDhhmmYYYY.ss (device TZ) ----------------
fmt_epoch() { # epoch -> MMDDhhmmYYYY.ss in $DEVICE_TZ
  TZ="$DEVICE_TZ" python3 -c '
import sys, datetime
e = int(sys.argv[1])
print(datetime.datetime.fromtimestamp(e).strftime("%m%d%H%M%Y.%S"))
' "$1"
}

expected_epoch_for() { # base_epoch -> base + host elapsed since run start
  local now; now="$(date +%s)"
  printf '%s' $(( $1 + now - START_HOST_EPOCH ))
}

# ---- adb helpers ------------------------------------------------------------
adb_cmd() { command -v "$ADB_BIN" >/dev/null 2>&1 || [ -x "$ADB_BIN" ]; }
adb_run() { "$ADB_BIN" -s "$SERIAL" "$@"; }
adb_shell() { "$ADB_BIN" -s "$SERIAL" shell "$@"; }
run_timed() { # seconds cmd...
  local secs="$1"; shift
  if command -v timeout >/dev/null 2>&1; then timeout "$secs" "$@"; else "$@"; fi
}

first_line() { printf '%s' "$1" | sed -n '1{/^$/d;p;q;}' | cut -c1-200; }

device_epoch() { # echoes epoch seconds or empty; rc 1 on failure
  local out rc
  out="$(adb_shell date +%s 2>/dev/null)"; rc=$?
  out="$(printf '%s' "$out" | tr -d '\r' | sed -n 's/^[[:space:]]*\([0-9][0-9]*\).*/\1/p' | head -1)"
  [ $rc -eq 0 ] && [ -n "$out" ] || return 1
  printf '%s' "$out"
}

approx_eq() { # a b tol
  local d=$(( $1 - $2 )); [ "$d" -lt 0 ] && d=$(( -d ))
  [ "$d" -le "$3" ]
}

set_clock_to_epoch() { # epoch_seconds ; sets global SET_ERR; rc!=0 on failure/readback mismatch
  local epoch="$1" fmt out rc dev exp
  fmt="$(fmt_epoch "$epoch")" || { SET_ERR="fmt_epoch($epoch) failed"; return 1; }
  out="$(adb_shell date "$fmt" 2>&1)"; rc=$?
  if [ $rc -ne 0 ]; then SET_ERR="adb shell date $fmt rc=$rc: $(first_line "$out")"; return 1; fi
  CLOCK_TOUCHED=1; NEEDS_RESTORE=1
  dev="$(device_epoch)" || { SET_ERR="readback after date $fmt failed"; return 1; }
  exp="$(expected_epoch_for "$epoch")"
  if ! approx_eq "$dev" "$exp" "$RESTORE_TOLERANCE"; then
    SET_ERR="readback mismatch after date $fmt: device=$dev expected~$exp (tol ${RESTORE_TOLERANCE}s)"
    return 1
  fi
  SET_ERR=""
  return 0
}

verify_original() { # rc 0 iff device epoch ~ expected original now
  local dev exp
  dev="$(device_epoch)" || return 1
  exp="$(expected_epoch_for "$ORIGINAL_EPOCH")"
  approx_eq "$dev" "$exp" "$RESTORE_TOLERANCE"
}

restore_original() { # set to ORIGINAL_EPOCH and verify; retries once
  local attempt saved_fmt
  [ -n "$ORIGINAL_EPOCH" ] || return 1
  saved_fmt="$(fmt_epoch "$ORIGINAL_EPOCH")" || return 1
  for attempt in 1 2; do
    if adb_shell date "$saved_fmt" >/dev/null 2>&1; then
      CLOCK_TOUCHED=1
      if verify_original; then
        NEEDS_RESTORE=0; RESTORE_VERIFIED="true"
        return 0
      fi
    fi
    warn "restore attempt $attempt did not verify (device epoch readback mismatch or date set failed)"
    sleep 1
  done
  RESTORE_VERIFIED="false"
  return 1
}

manual_restore_hint() {
  if [ -n "$ORIGINAL_EPOCH" ]; then
    printf 'MANUAL RESTORE: adb -s %s root; adb -s %s shell date %s  # then verify: adb -s %s shell date +%%s (expect ~%s)\n' \
      "$SERIAL" "$SERIAL" "$(fmt_epoch "$ORIGINAL_EPOCH" 2>/dev/null)" "$SERIAL" "$ORIGINAL_EPOCH"
    if [ -n "${SAVED_AUTO_TIME:-}" ] || [ -n "${SAVED_AUTO_TZ:-}" ]; then
      printf 'MANUAL RESTORE: adb -s %s shell settings put global auto_time %s; adb -s %s shell settings put global auto_time_zone %s\n' \
        "$SERIAL" "${SAVED_AUTO_TIME:-1}" "$SERIAL" "${SAVED_AUTO_TZ:-1}"
    fi
  fi
}

trap_restore_on_exit() {
  if [ "$NEEDS_RESTORE" = 1 ] && [ -n "$ORIGINAL_EPOCH" ]; then
    warn "exit trap: clock still moved, attempting restore"
    restore_original || true
  fi
  restore_auto_time || true
}
trap trap_restore_on_exit EXIT
trap 'ABORT_REASON="signal interrupted run"; if [ "$NEEDS_RESTORE" = 1 ]; then restore_original || true; fi; restore_auto_time || true; render_outputs; exit 2' INT TERM

# ---- result rows --------------------------------------------------------------
emit_row() { # kind offset_label offset_seconds check status snippet
  local kind="$1" olabel="$2" osecs="$3" check="$4" status="$5" snippet="$6"
  CM_SNIPPET="$snippet" python3 - "$ROWS_FILE" "$SERIAL" "$kind" "$olabel" "$osecs" "$check" "$status" <<'PY' >> "$ROWS_FILE"
import json, os, sys
path, target, kind, olabel, osecs, check, status = sys.argv[1:8]
snip = os.environ.get("CM_SNIPPET", "")
snip = " ".join(snip.split())[:200]
row = {"target": target, "kind": kind, "offset_label": olabel,
       "offset_seconds": int(osecs), "check": check, "status": status,
       "snippet": snip}
with open(path, "a", encoding="utf-8") as f:
    f.write(json.dumps(row) + "\n")
PY
}

run_checks_for_cell() { # kind offset_label offset_seconds ; emits one row per check
  local kind="$1" olabel="$2" osecs="$3" check fn
  for check in $CHECKS; do
    fn="check_$(printf '%s' "$check" | tr '-' '_')"
    if ! declare -F "$fn" >/dev/null 2>&1; then
      emit_row "$kind" "$olabel" "$osecs" "$check" "ERROR" "unknown check '$check' (no stub function $fn)"
      continue
    fi
    CURRENT_OFFSET_SEC="$osecs"
    CHECK_STATUS="ERROR"; CHECK_SNIPPET="check produced no verdict"
    "$fn" || true
    case "$CHECK_STATUS" in PASS|FAIL|ERROR) ;; *) CHECK_STATUS="ERROR"; CHECK_SNIPPET="invalid verdict '$CHECK_STATUS': $CHECK_SNIPPET" ;; esac
    emit_row "$kind" "$olabel" "$osecs" "$check" "$CHECK_STATUS" "$CHECK_SNIPPET"
    log "cell=$kind offset=$olabel check=$check status=$CHECK_STATUS snippet=$(printf '%s' "$CHECK_SNIPPET" | cut -c1-120)"
  done
}

emit_all_error() { # kind offset_label offset_seconds snippet
  local kind="$1" olabel="$2" osecs="$3" snip="$4" check
  for check in $CHECKS; do
    emit_row "$kind" "$olabel" "$osecs" "$check" "ERROR" "$snip"
  done
}

# ---- probe stubs --------------------------------------------------------------
# Each sets CHECK_STATUS (PASS|FAIL|ERROR) and CHECK_SNIPPET.
# PASS = probe ran and saw no hard-error signature (stub semantics, see header).

capture_logcat() { # sets LOGCAT_TEXT, LOGCAT_RC
  LOGCAT_TEXT="$(run_timed "$CHECK_TIMEOUT" "$ADB_BIN" -s "$SERIAL" logcat -d -t 300 2>/dev/null)"
  LOGCAT_RC=$?
}

check_sip_register() {
  # Fresh buffer per cell: clear first so "no evidence" is honest (no renewal
  # attempt observed in this cell - needs SIP account fixture + trigger).
  run_timed "$CHECK_TIMEOUT" "$ADB_BIN" -s "$SERIAL" logcat -c >/dev/null 2>&1 || true
  capture_logcat
  if [ "$LOGCAT_RC" -ne 0 ]; then CHECK_STATUS="ERROR"; CHECK_SNIPPET="logcat -d failed rc=$LOGCAT_RC"; return; fi
  local hit bad
  hit="$(printf '%s\n' "$LOGCAT_TEXT" | grep -i -E 'registration ok|registered successfully|REGISTER.*200|200 OK' | head -1 || true)"
  bad="$(printf '%s\n' "$LOGCAT_TEXT" | grep -i -E 'registration (failed|error)|register.*(401|403|408|500|503)|digest.*(401|stale)' | head -1 || true)"
  if [ -n "$hit" ]; then CHECK_STATUS="PASS"; CHECK_SNIPPET="observed: $(first_line "$hit")";
  elif [ -n "$bad" ]; then CHECK_STATUS="FAIL"; CHECK_SNIPPET="observed failure: $(first_line "$bad")";
  else CHECK_STATUS="ERROR"; CHECK_SNIPPET="no registration evidence in cleared buffer (needs SIP account fixture + renewal trigger; absence is not proof of breakage)"; fi
}

check_tls_probe() {
  capture_logcat
  if [ "$LOGCAT_RC" -ne 0 ]; then CHECK_STATUS="ERROR"; CHECK_SNIPPET="logcat -d failed rc=$LOGCAT_RC"; return; fi
  local hit
  hit="$(printf '%s\n' "$LOGCAT_TEXT" | grep -i -E 'certificate.*(expired|not yet valid)|cert.*not yet valid|SSLHandshakeException|CertificateException|tls.*handshake.*fail' | head -1 || true)"
  if [ -n "$hit" ]; then CHECK_STATUS="FAIL"; CHECK_SNIPPET="observed: $(first_line "$hit")";
  else CHECK_STATUS="PASS"; CHECK_SNIPPET="no TLS/cert validity error signature in logcat (stub)"; fi
}

check_remote_ping() {
  if ! command -v "$ES_REMOTE_BIN" >/dev/null 2>&1 && [ ! -x "$ES_REMOTE_BIN" ]; then
    CHECK_STATUS="ERROR"; CHECK_SNIPPET="es-remote not found ('$ES_REMOTE_BIN'); set --es-remote-bin"; return
  fi
  local out rc
  out="$(run_timed "$CHECK_TIMEOUT" "$ES_REMOTE_BIN" --serial "$SERIAL" ping 2>&1)"; rc=$?
  local offset="${CURRENT_OFFSET_SEC:-0}"
  local expect_stale=0; [ "$offset" -ge 60 ] || [ "$offset" -le -60 ] && expect_stale=1
  if [ $rc -eq 124 ]; then CHECK_STATUS="ERROR"; CHECK_SNIPPET="es-remote --serial $SERIAL ping timed out after ${CHECK_TIMEOUT}s";
  elif [ "$expect_stale" -eq 1 ]; then
    # Guard window is 60s: a skewed clock MUST be refused as STALE_TIMESTAMP.
    if [ $rc -ne 0 ] && printf '%s' "$out" | grep -q "STALE_TIMESTAMP"; then
      CHECK_STATUS="PASS"; CHECK_SNIPPET="es-remote correctly STALE_TIMESTAMP at offset ${offset}s: $(first_line "$out")";
    else CHECK_STATUS="FAIL"; CHECK_SNIPPET="es-remote ping at offset ${offset}s expected STALE_TIMESTAMP, rc=$rc: $(first_line "$out")"; fi
  elif [ $rc -eq 0 ]; then CHECK_STATUS="PASS"; CHECK_SNIPPET="es-remote ping rc=0 at offset ${offset}s: $(first_line "$out")";
  else CHECK_STATUS="FAIL"; CHECK_SNIPPET="es-remote ping rc=$rc at offset ${offset}s: $(first_line "$out")"; fi
}

check_timer_probe() {
  local out rc
  out="$(run_timed "$CHECK_TIMEOUT" "$ADB_BIN" -s "$SERIAL" shell dumpsys alarm 2>&1)"; rc=$?
  if [ $rc -eq 124 ]; then CHECK_STATUS="ERROR"; CHECK_SNIPPET="dumpsys alarm timed out after ${CHECK_TIMEOUT}s"; return; fi
  if [ $rc -ne 0 ]; then CHECK_STATUS="ERROR"; CHECK_SNIPPET="dumpsys alarm rc=$rc: $(first_line "$out")"; return; fi
  if [ -z "$(printf '%s' "$out" | tr -d '[:space:]')" ]; then CHECK_STATUS="FAIL"; CHECK_SNIPPET="dumpsys alarm empty (stub)"; return; fi
  CHECK_STATUS="PASS"; CHECK_SNIPPET="dumpsys alarm: $(first_line "$out")"
}

# ---- mid-call jump stubs --------------------------------------------------------
start_call_stub() {
  log "midcall: start_call"
  if [ -n "${CLOCK_MATRIX_START_CALL_CMD:-}" ]; then
    log "midcall: start_call hook: $CLOCK_MATRIX_START_CALL_CMD"
    eval "$CLOCK_MATRIX_START_CALL_CMD" || warn "start_call hook rc=$?"
  else
    log "midcall: start_call stub (no CLOCK_MATRIX_START_CALL_CMD wired; lead places a real call here)"
  fi
}

end_call_stub() {
  log "midcall: end_call"
  if [ -n "${CLOCK_MATRIX_END_CALL_CMD:-}" ]; then
    log "midcall: end_call hook: $CLOCK_MATRIX_END_CALL_CMD"
    eval "$CLOCK_MATRIX_END_CALL_CMD" || warn "end_call hook rc=$?"
  else
    log "midcall: end_call stub (no CLOCK_MATRIX_END_CALL_CMD wired)"
  fi
}

jump_now() { # default stub: set clock to ORIGINAL+MIDJUMP_OFFSET, verified.
           # Lead may override via CLOCK_MATRIX_JUMP_CMD (real mid-call jump).
  log "midcall: jump_now (offset ${MIDJUMP_OFFSET}s)"
  if [ -n "${CLOCK_MATRIX_JUMP_CMD:-}" ]; then
    log "midcall: jump_now hook: $CLOCK_MATRIX_JUMP_CMD"
    eval "$CLOCK_MATRIX_JUMP_CMD"
    return $?
  fi
  local target=$(( ORIGINAL_EPOCH + MIDJUMP_OFFSET ))
  set_clock_to_epoch "$target"
}

# ---- rendering ------------------------------------------------------------------
render_outputs() {
  CM_TARGET="$SERIAL" CM_PACKAGE="$PACKAGE" CM_ORIGINAL_EPOCH="$ORIGINAL_EPOCH" \
  CM_DEVICE_TZ="$DEVICE_TZ" CM_RESTORE_VERIFIED="$RESTORE_VERIFIED" \
  CM_ABORTED="$ABORT_REASON" CM_FAKE_ADB="$FAKE_ADB" CM_ADB_BIN="$ADB_BIN" \
  python3 - "$ROWS_FILE" "$OUT_DIR/matrix.json" "$OUT_DIR/matrix.md" <<'PY'
import json, os, sys
rows_path, json_path, md_path = sys.argv[1:4]
rows = []
try:
    with open(rows_path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                rows.append(json.loads(line))
except FileNotFoundError:
    rows = []
cells = {}
order = []
for r in rows:
    key = (r["kind"], r["offset_label"], r["offset_seconds"])
    if key not in cells:
        cells[key] = {"kind": r["kind"], "offset_label": r["offset_label"],
                      "offset_seconds": r["offset_seconds"], "checks": []}
        order.append(key)
    cells[key]["checks"].append({"check": r["check"], "status": r["status"],
                                  "snippet": r["snippet"]})
pass_c = sum(1 for r in rows if r["status"] == "PASS")
fail_c = sum(1 for r in rows if r["status"] == "FAIL")
err_c  = sum(1 for r in rows if r["status"] == "ERROR")
red = fail_c + err_c
doc = {
    "tool": "clock_matrix.sh",
    "target": os.environ.get("CM_TARGET", ""),
    "package": os.environ.get("CM_PACKAGE", ""),
    "adb_bin": os.environ.get("CM_ADB_BIN", ""),
    "fake_adb": os.environ.get("CM_FAKE_ADB", ""),
    "original_epoch": os.environ.get("CM_ORIGINAL_EPOCH", ""),
    "device_tz": os.environ.get("CM_DEVICE_TZ", ""),
    "restore_verified": os.environ.get("CM_RESTORE_VERIFIED", ""),
    "aborted": os.environ.get("CM_ABORTED", ""),
    "counts": {"total": len(rows), "PASS": pass_c, "FAIL": fail_c,
               "ERROR": err_c, "red": red},
    "cells": [cells[k] for k in order],
    "results": rows,
}
with open(json_path, "w", encoding="utf-8") as f:
    json.dump(doc, f, indent=2)
    f.write("\n")
md = []
md.append("# Wrong-clock matrix (#598 prototype)")
md.append("")
md.append(f"- Target: `{doc['target']}`  Package: `{doc['package']}`")
md.append(f"- Original epoch (saved): `{doc['original_epoch']}`  Device TZ: `{doc['device_tz']}`")
md.append(f"- Restore verified: `{doc['restore_verified']}`" +
          (f"  Aborted: {doc['aborted']}" if doc["aborted"] else ""))
md.append(f"- Counts: total={len(rows)} PASS={pass_c} FAIL={fail_c} ERROR={err_c} red={red}")
md.append("")
md.append("| Target | Offset | Check | Status | Evidence |")
md.append("| --- | --- | --- | --- | --- |")
for r in rows:
    ev = r["snippet"].replace("|", "\\|").replace("\n", " ")
    md.append(f"| `{r['target']}` | {r['offset_label']} | {r['check']} | **{r['status']}** | {ev} |")
md.append("")
with open(md_path, "w", encoding="utf-8") as f:
    f.write("\n".join(md))
print(f"red={red} pass={pass_c} fail={fail_c} error={err_c} total={len(rows)}")
PY
}

prereq_fail() { # reason ; renders partial outputs, exits 2
  ABORT_REASON="prereq: $1"
  log "PREREQ FAIL: $1"
  if [ "$CLOCK_TOUCHED" = 1 ] && [ "$NEEDS_RESTORE" = 1 ]; then
    restore_original || true
  fi
  render_outputs >/dev/null 2>&1 || true
  manual_restore_hint || true
  exit 2
}

safety_abort() { # reason ; renders partial outputs, exits 2. Never proceeds.
  ABORT_REASON="$1"
  RESTORE_VERIFIED="false"
  restore_auto_time || true
  log "SAFETY ABORT: $1"
  render_outputs >/dev/null 2>&1 || true
  manual_restore_hint || true
  exit 2
}

restore_auto_time() {
  if [ -n "${SAVED_AUTO_TIME:-}" ]; then adb_shell settings put global auto_time "$SAVED_AUTO_TIME" >/dev/null 2>&1 || true; fi
  if [ -n "${SAVED_AUTO_TZ:-}" ]; then adb_shell settings put global auto_time_zone "$SAVED_AUTO_TZ" >/dev/null 2>&1 || true; fi
}

# ---- prereqs ----------------------------------------------------------------------
[ -n "$SERIAL" ] || prereq_fail "emulator serial required (--serial SERIAL or positional)"
adb_cmd || prereq_fail "adb binary not executable/found: '$ADB_BIN' (set --adb or --fake-adb; NEED in FINDINGS if missing on seat)"
if [ -n "$FAKE_ADB" ] && [ ! -x "$FAKE_ADB" ]; then prereq_fail "--fake-adb PATH not executable: $FAKE_ADB"; fi

log "target=$SERIAL adb=$ADB_BIN package=$PACKAGE fake_adb=${FAKE_ADB:-none} out=$OUT_DIR"

# boot_completed poll
boot_deadline=$(( $(date +%s) + BOOT_TIMEOUT ))
boot_ok=0
while :; do
  boot_val="$(adb_shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')"
  if [ "$boot_val" = "1" ]; then boot_ok=1; break; fi
  [ "$(date +%s)" -lt "$boot_deadline" ] || break
  sleep 2
done
[ "$boot_ok" = 1 ] || prereq_fail "sys.boot_completed != 1 after ${BOOT_TIMEOUT}s (last value: '$boot_val')"

# EvenSteven installed? (install from --apk if absent and allowed)
pm_out="$(adb_shell pm path "$PACKAGE" 2>/dev/null | tr -d '\r')"
if printf '%s' "$pm_out" | grep -q "package:"; then
  log "installed: $(first_line "$pm_out")"
elif [ "$NO_INSTALL" = 1 ]; then
  prereq_fail "package $PACKAGE not installed and --no-install set"
elif [ -n "$APK" ]; then
  [ -f "$APK" ] || prereq_fail "--apk file not found: $APK"
  log "installing $APK ..."
  inst_out="$(run_timed 120 "$ADB_BIN" -s "$SERIAL" install -r "$APK" 2>&1)"; inst_rc=$?
  [ $inst_rc -eq 0 ] || prereq_fail "adb install -r failed rc=$inst_rc: $(first_line "$inst_out")"
  pm_out="$(adb_shell pm path "$PACKAGE" 2>/dev/null | tr -d '\r')"
  printf '%s' "$pm_out" | grep -q "package:" || prereq_fail "package $PACKAGE still not installed after install: $(first_line "$inst_out")"
  log "installed: $(first_line "$pm_out")"
else
  prereq_fail "package $PACKAGE not installed and no --apk given to install from"
fi

# adb root (emulator debug image) + settable probe at the saved epoch itself
root_out="$(run_timed "$CHECK_TIMEOUT" "$ADB_BIN" -s "$SERIAL" root 2>&1)"; root_rc=$?
[ $root_rc -eq 0 ] || prereq_fail "adb root failed rc=$root_rc: $(first_line "$root_out")"
log "adb root rc=0: $(first_line "$root_out")"
run_timed "$CHECK_TIMEOUT" "$ADB_BIN" -s "$SERIAL" wait-for-device >/dev/null 2>&1 || true

DEVICE_TZ="$(adb_shell getprop persist.sys.timezone 2>/dev/null | tr -d '\r' | sed 's/[[:space:]]*$//')"
[ -n "$DEVICE_TZ" ] || DEVICE_TZ="UTC"

ORIGINAL_EPOCH="$(device_epoch)" || prereq_fail "cannot read device epoch via 'adb shell date +%s'"
case "$ORIGINAL_EPOCH" in *[!0-9-]*) prereq_fail "device epoch not numeric: '$ORIGINAL_EPOCH'" ;; esac
log "saved original epoch=$ORIGINAL_EPOCH device_tz=$DEVICE_TZ"

# disable auto_time so NTP does not fight offsets (best effort, saved+restored)
SAVED_AUTO_TIME="$(adb_shell settings get global auto_time 2>/dev/null | tr -d '\r')"
SAVED_AUTO_TZ="$(adb_shell settings get global auto_time_zone 2>/dev/null | tr -d '\r')"
adb_shell settings put global auto_time 0 >/dev/null 2>&1 || warn "could not disable auto_time (continuing; offsets may be corrected by NTP)"
adb_shell settings put global auto_time_zone 0 >/dev/null 2>&1 || warn "could not disable auto_time_zone (continuing)"

# settable probe: set to the very same epoch (no wall-clock change beyond
# 1s format resolution), read back, verify. Proves root+date-set works
# before any cell moves the clock.
set_clock_to_epoch "$ORIGINAL_EPOCH" || prereq_fail "adb root/date-set probe failed: ${SET_ERR:-unknown}"
restore_original || prereq_fail "restore after settable probe failed: ${SET_ERR:-unknown} (clock may be moved; see manual restore line)"
log "prereqs OK: boot_completed=1 installed=$PACKAGE adb-root date-settable probe passed"

# ---- cells --------------------------------------------------------------------------
LABELS="$(labels_for_offsets)"
off_list="$OFFSETS"; lab_list="$LABELS"
i=0
for off in $off_list; do
  i=$((i+1))
  label="$(printf '%s' "$lab_list" | cut -d' ' -f"$i")"
  [ -n "$label" ] || label="${off}s"
  target=$(( ORIGINAL_EPOCH + off ))
  log "cell offset $label ($off s): setting suffix target epoch=$target"
  if ! set_clock_to_epoch "$target"; then
    errsnip="offset set/readback failed: ${SET_ERR:-unknown}"
    warn "$errsnip"
    emit_all_error "offset" "$label" "$off" "$errsnip"
    if ! restore_original; then
      safety_abort "restore failed after failed offset set for cell $label; refusing to proceed (device clock may still be moved)"
    fi
    continue
  fi
  run_checks_for_cell "offset" "$label" "$off"
  if ! restore_original; then
    safety_abort "restore FAILED after cell $label; refusing to proceed (device clock may still be moved)"
  fi
  log "cell offset $label: restored original epoch verified"
done

# mid-call jump cell: start_call -> jump_now -> checks -> end_call -> restore
log "cell midcall: start_call -> jump_now(${MIDJUMP_OFFSET}s) -> checks -> end_call -> restore"
start_call_stub
if ! jump_now; then
  errsnip="jump_now failed: ${SET_ERR:-hook rc=$?}"
  warn "$errsnip"
  emit_all_error "midcall" "$MIDJUMP_LABEL" "$MIDJUMP_OFFSET" "$errsnip"
else
  run_checks_for_cell "midcall" "$MIDJUMP_LABEL" "$MIDJUMP_OFFSET"
fi
end_call_stub
if ! restore_original; then
  safety_abort "restore FAILED after midcall cell; refusing to proceed (device clock may still be moved)"
fi
log "cell midcall: restored original epoch verified"

restore_auto_time

# final verify (defence in depth; already restored after last cell)
if ! verify_original; then
  safety_abort "final restore verification failed"
fi
RESTORE_VERIFIED="true"

render_out="$(render_outputs)"
log "rendered $OUT_DIR/matrix.json and $OUT_DIR/matrix.md ($render_out)"
red_count="$(printf '%s' "$render_out" | sed -n 's/.*red=\([0-9][0-9]*\).*/\1/p')"
printf '%s\n' "$render_out"
printf 'Wrote %s and %s\n' "$OUT_DIR/matrix.json" "$OUT_DIR/matrix.md"
if [ "${red_count:-0}" -gt 0 ]; then
  exit 1
fi
exit 0
