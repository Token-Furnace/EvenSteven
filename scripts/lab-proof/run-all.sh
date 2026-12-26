#!/usr/bin/env bash
# run-all.sh - one command for the combined #845+#844 emulator proof.
#
#   SERIAL=emulator-5598 scripts/lab-proof/run-all.sh
#   SERIAL=emulator-5598 APK=from-builder/emulator-x86_64.apk scripts/lab-proof/run-all.sh
#   SERIAL=emulator-5598 ACCOUNT=<sip-account> SRC_WAV=tone.wav scripts/lab-proof/run-all.sh
#
# Runs the ring proof (always) and the WAV proof (when ACCOUNT is set), and
# prints one final line. Arguments are passed to the ring driver only.
#   RING_ALL: PASS|FAIL exit N
#   WAV_ALL:  PASS|FAIL|SKIP ...
#
# Exit: 0 both PASS (or WAV skipped), 1 any FAIL, 2 setup failure.
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
rc=0

"$HERE/ring-proof.sh" "$@" || rc=$?
ring_rc=$rc
if [ "$ring_rc" = 0 ]; then echo "RING_ALL: PASS"; else echo "RING_ALL: FAIL exit $ring_rc"; fi

if [ -n "${ACCOUNT:-}" ]; then
  "$HERE/wav-proof.sh" || rc=$?
  if [ "$rc" = 0 ] && [ "$ring_rc" = 0 ]; then echo "WAV_ALL: PASS"; else echo "WAV_ALL: FAIL exit $rc"; fi
else
  echo "WAV_ALL: SKIP (set ACCOUNT=<sip-account> to run the #845 WAV proof)"
  rc=$ring_rc
fi

echo "LAB PROOF: $([ "$rc" = 0 ] && echo PASS || echo FAIL) exit $rc"
exit "$rc"
