#!/usr/bin/env bash
# fake-adb.sh -- fake `adb` for testing scripts/clock_matrix.sh without a device.
#
# Implements ONLY the adb surface clock_matrix.sh uses:
#   adb -s SERIAL root | wait-for-device
#   adb -s SERIAL shell getprop sys.boot_completed|persist.sys.timezone
#   adb -s SERIAL shell date [+%s | MMDDhhmmYYYY.ss] | date (no args)
#   adb -s SERIAL shell pm path PKG
#   adb -s SERIAL install -r APK
#   adb -s SERIAL shell settings get|put global auto_time|auto_time_zone
#   adb -s SERIAL shell dumpsys alarm
#   adb -s SERIAL logcat -d -t N
#
# State (clock epoch, rooted flag, install flag, counters, logs) lives in
# $FAKE_ADB_STATE_DIR (default: ./.fake-adb-state). clock_matrix.sh sets that
# to <out-dir>/fake-adb-state in --fake-adb mode when unset. The clock is
# FROZEN (does not advance between reads) -- this is deliberate: exact target
# epochs can be asserted in date-sets.log. clock_matrix.sh tolerates this
# via --restore-tolerance (expected = original + host elapsed; a frozen
# clock stays within tolerance for a fast run).
#
# Deterministic fake behaviour (TEST FIXTURE ONLY, not a claim about the
# real app):
#   * initial epoch $FAKE_ADB_INITIAL_EPOCH (default 1766188800 =
#     2025-12-20T00:00:00Z), stored on first use.
#   * `date MMDDhhmmYYYY.ss` refuses (rc=1) until `adb root` was called --
#     proving clock_matrix.sh roots before setting dates.
#   * boot_completed returns empty on the 1st poll, 1 from the 2nd on --
#     proving the poll loop runs.
#   * package counts as installed only after `install -r <existing file>`
#     (or FAKE_ADB_PREINSTALLED=1).
#   * logcat always contains a "Registration Ok" line; contains a TLS
#     "certificate not yet valid" line when the clock is >300 days BEFORE the
#     initial epoch, and "certificate expired" when >300 days after. This
#     makes clock_matrix.sh's tls-probe FAIL exactly on the -1year cell.
#   * FAKE_ADB_BREAK_AFTER_N_SETS=N: date sets after the Nth successful set
#     fail rc=1 (used to prove clock_matrix.sh safety-aborts exit 2 when a
#     restore cannot be performed).
#
# Evidence files in the state dir: date-sets.log (every date set attempt
# that parsed, with resulting epoch; FAIL lines for refused sets),
# calls.log (every invocation).

set -u

STATE_DIR="${FAKE_ADB_STATE_DIR:-./.fake-adb-state}"
mkdir -p "$STATE_DIR"
EPOCH_FILE="$STATE_DIR/epoch"
INITIAL_FILE="$STATE_DIR/initial_epoch"
ROOTED_FILE="$STATE_DIR/rooted"
INSTALLED_FILE="$STATE_DIR/installed"
BOOT_COUNT_FILE="$STATE_DIR/boot_polls"
SETS_COUNT_FILE="$STATE_DIR/date_set_attempts"
CALLS_LOG="$STATE_DIR/calls.log"
SETS_LOG="$STATE_DIR/date-sets.log"

printf '%s\n' "$*" >> "$CALLS_LOG"

if [ ! -f "$INITIAL_FILE" ]; then
  printf '%s' "${FAKE_ADB_INITIAL_EPOCH:-1766188800}" > "$INITIAL_FILE"
  cp "$INITIAL_FILE" "$EPOCH_FILE"
fi
INITIAL_EPOCH="$(cat "$INITIAL_FILE")"
current_epoch() { cat "$EPOCH_FILE" 2>/dev/null || printf '%s' "$INITIAL_EPOCH"; }

fmt_from_epoch() { # epoch -> human (toybox-like) UTC string
  python3 -c '
import sys, datetime
e = int(sys.argv[1])
print(datetime.datetime.fromtimestamp(e, datetime.timezone.utc).strftime("%a %b %d %H:%M:%S UTC %Y"))
' "$1"
}

# ---- strip leading -s SERIAL (and tolerate -H/-P) ---------------------------
while [ $# -gt 0 ]; do
  case "$1" in
    -s) shift 2 ;;
    -H|-P) shift 2 ;;
    *) break ;;
  esac
done
[ $# -gt 0 ] || { echo "fake-adb: no command" >&2; exit 1; }
CMD="$1"; shift

case "$CMD" in
  root)
    : > "$ROOTED_FILE"
    echo "restarting adbd as root"
    exit 0 ;;
  wait-for-device)
    exit 0 ;;
  devices)
    echo "emulator-5554	device"
    exit 0 ;;
  install)
    apk=""
    for a in "$@"; do case "$a" in -*) ;; *) apk="$a" ;; esac; done
    if [ -n "$apk" ] && [ -f "$apk" ]; then
      : > "$INSTALLED_FILE"
      echo "Success"
      exit 0
    fi
    echo "fake-adb: install: no such file: $apk" >&2
    exit 1 ;;
  logcat)
    epoch="$(current_epoch)"
    delta=$(( epoch - INITIAL_EPOCH ))
    echo "I/SIP     ( 1234): Registration Ok (200 OK)"
    echo "I/TLS     ( 1234): TLS handshake ok"
    if [ "$delta" -le -25920000 ]; then
      echo "E/TLS     ( 1234): CertificateException: certificate not yet valid (fake: device clock >300d before initial)"
    elif [ "$delta" -ge 25920000 ]; then
      echo "E/TLS     ( 1234): CertificateException: certificate expired (fake: device clock >300d after initial)"
    fi
    echo "I/TIMER   ( 1234): fake alarm dump follows via dumpsys"
    exit 0 ;;
  shell)
    [ $# -ge 1 ] || { echo "fake-adb: shell needs a command" >&2; exit 1; }
    SUB="$1"; shift
    case "$SUB" in
      getprop)
        case "${1:-}" in
          sys.boot_completed)
            n=0; [ -f "$BOOT_COUNT_FILE" ] && n="$(cat "$BOOT_COUNT_FILE")"
            n=$((n+1)); printf '%s' "$n" > "$BOOT_COUNT_FILE"
            if [ "$n" -ge 2 ]; then echo 1; else echo ""; fi
            exit 0 ;;
          persist.sys.timezone)
            echo "${FAKE_ADB_TZ:-UTC}"
            exit 0 ;;
          *) echo ""; exit 0 ;;
        esac ;;
      date)
        epoch="$(current_epoch)"
        if [ $# -eq 0 ]; then
          fmt_from_epoch "$epoch"
          exit 0
        fi
        case "$1" in
          '+%s') echo "$epoch"; exit 0 ;;
          '+%s.%N') echo "$epoch.000000000"; exit 0 ;;
          -u) # tolerate `date -u +%s`
            if [ "${2:-}" = '+%s' ]; then echo "$epoch"; exit 0; fi
            fmt_from_epoch "$epoch"; exit 0 ;;
          *)
            arg="$1"
            # count attempts; optional breakage injection
            n=0; [ -f "$SETS_COUNT_FILE" ] && n="$(cat "$SETS_COUNT_FILE")"
            n=$((n+1)); printf '%s' "$n" > "$SETS_COUNT_FILE"
            if [ -n "${FAKE_ADB_BREAK_AFTER_N_SETS:-}" ] && [ "$n" -gt "$FAKE_ADB_BREAK_AFTER_N_SETS" ]; then
              printf 'FAIL arg=%s reason=break-after-%s attempt=%s\n' "$arg" "$FAKE_ADB_BREAK_AFTER_N_SETS" "$n" >> "$SETS_LOG"
              echo "fake-adb: date: Operation not permitted (injected break)" >&2
              exit 1
            fi
            if [ ! -f "$ROOTED_FILE" ]; then
              printf 'FAIL arg=%s reason=not-rooted attempt=%s\n' "$arg" "$n" >> "$SETS_LOG"
              echo "date: Permission denied (fake: adb root required first)" >&2
              exit 1
            fi
            new_epoch="$(python3 -c '
import calendar, datetime, sys
s = sys.argv[1]
dt = datetime.datetime.strptime(s, "%m%d%H%M%Y.%S")
print(calendar.timegm(dt.timetuple()))
' "$arg" 2>/dev/null)" || {
              printf 'FAIL arg=%s reason=unparseable attempt=%s\n' "$arg" "$n" >> "$SETS_LOG"
              echo "fake-adb: date: bad format: $arg" >&2
              exit 1
            }
            # Silent-restore-fail injection: sets targeting the initial epoch
            # after attempt N return rc=0 but do not apply (models a device
            # that accepts the command yet keeps the skewed clock).
            if [ -n "${FAKE_ADB_SILENT_RESTORE_FAIL_AFTER:-}" ] && [ "$n" -gt "$FAKE_ADB_SILENT_RESTORE_FAIL_AFTER" ] && [ "$new_epoch" = "$INITIAL_EPOCH" ]; then
              printf 'SET-SILENT-FAIL arg=%s epoch=%s attempt=%s\n' "$arg" "$new_epoch" "$n" >> "$SETS_LOG"
              fmt_from_epoch "$new_epoch"
              exit 0
            fi
            printf '%s' "$new_epoch" > "$EPOCH_FILE"
            printf 'SET arg=%s epoch=%s attempt=%s\n' "$arg" "$new_epoch" "$n" >> "$SETS_LOG"
            fmt_from_epoch "$new_epoch"
            exit 0 ;;
        esac ;;
      pm)
        # pm path PKG
        if [ "${1:-}" = "path" ]; then
          if [ -f "$INSTALLED_FILE" ] || [ "${FAKE_ADB_PREINSTALLED:-0}" = "1" ]; then
            echo "package:/data/app/${2:-org.evensteven.phone}-1/base.apk"
            exit 0
          fi
          echo ""
          exit 0
        fi
        echo "fake-adb: unhandled pm $*" >&2; exit 1 ;;
      settings)
        # settings get global auto_time | settings put global auto_time 0
        op="${1:-}"; key="${3:-}"
        valfile="$STATE_DIR/settings-$key"
        if [ "$op" = "get" ]; then
          if [ -f "$valfile" ]; then cat "$valfile"; echo ""; else echo 1; fi
          exit 0
        elif [ "$op" = "put" ]; then
          printf '%s' "${4:-}" > "$valfile"
          echo ""
          exit 0
        fi
        echo "fake-adb: unhandled settings $*" >&2; exit 1 ;;
      dumpsys)
        if [ "${1:-}" = "alarm" ]; then
          echo "FAKE_ALARM next_wakeup_epoch=$(current_epoch)"
          echo "FAKE_ALARM count=1"
          exit 0
        fi
        echo "fake-adb: unhandled dumpsys $*" >&2; exit 1 ;;
      *)
        echo "fake-adb: unhandled shell command: $SUB $*" >&2
        exit 1 ;;
    esac ;;
  *)
    echo "fake-adb: unhandled command: $CMD $*" >&2
    exit 1 ;;
esac
