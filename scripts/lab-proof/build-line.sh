#!/usr/bin/env bash
# build-line.sh - the one BUILD line for an emulator serial, or why it is
# unavailable. Used by every lab-proof driver so PASS/FAIL reports carry the
# exact installed build (es-ship fresh).
#
#   scripts/lab-proof/build-line.sh emulator-5598
#   SERIAL=emulator-5598 scripts/lab-proof/build-line.sh
#
# Always exits 0: a missing BUILD line is reported, never fatal.
set -uo pipefail
SERIAL="${1:-${SERIAL:-}}"
if [ -n "${BUILD_LINE:-}" ]; then echo "$BUILD_LINE"; exit 0; fi
port="${SERIAL##*-}"
case "$SERIAL" in
  emulator-*) ;;
  *) echo "BUILD line unavailable: SERIAL=${SERIAL:-<empty>} is not an emulator serial"; exit 0 ;;
esac
if ! command -v es-ship >/dev/null 2>&1; then
  echo "BUILD line unavailable: es-ship is not on PATH"
  exit 0
fi
out="$(timeout 180 es-ship fresh "emu$port" 2>&1 || true)"
line="$(printf '%s\n' "$out" | grep -m1 '^BUILD' || true)"
if [ -n "$line" ]; then
  echo "$line"
else
  echo "BUILD line unavailable: es-ship fresh emu$port: $(printf '%s\n' "$out" | tail -1)"
fi
