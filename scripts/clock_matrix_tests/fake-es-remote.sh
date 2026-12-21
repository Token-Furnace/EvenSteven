#!/usr/bin/env bash
# fake-es-remote.sh -- skew-aware es-remote stub for clock_matrix.sh remote-ping.
# Reads fake-adb state (epoch vs initial) from $FAKE_ADB_STATE_DIR (fallback
# ./fake-adb-state); |skew|>=60 -> STALE_TIMESTAMP error like the real guard.
set -u
printf 'fake-es-remote args: %s
' "$*" >> "${FAKE_ES_REMOTE_LOG:-./fake-es-remote.log}"
case " $* " in
  *" ping "*)
    state_dir="${FAKE_ADB_STATE_DIR:-./fake-adb-state}"
    epoch="$(cat "$state_dir/epoch" 2>/dev/null || echo 0)"
    initial="$(cat "$state_dir/initial_epoch" 2>/dev/null || echo "$epoch")"
    skew=$(( epoch - initial ))
    if [ "$skew" -ge 60 ] || [ "$skew" -le -60 ]; then
      echo '{"code":"STALE_TIMESTAMP","message":"timestamp_skew"}'; exit 1
    fi
    echo "pong (fake-es-remote)"; exit 0 ;;
  *) echo "fake-es-remote: expected '<--serial S> ping', got: $*" >&2; exit 1 ;;
esac
