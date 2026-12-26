#!/bin/bash
# Reproduce the CI "Unit tests + script checks" script battery on the merged tree.
cd "$(dirname "$0")/.." || exit 1
fail=0
run() {
  name="$1"; shift
  echo "=== $name"
  "$@" > /tmp/sc.out 2>&1
  rc=$?
  tail -2 /tmp/sc.out
  echo "=== $name EXIT=$rc"
  if [ $rc -ne 0 ]; then fail=1; fi
}
run unittest-discover python3 -m unittest discover -s scripts -p 'test_*.py'
echo "=== conformance"
( cd scripts/conformance && python3 -m unittest ) > /tmp/sc.out 2>&1
rc=$?
tail -2 /tmp/sc.out
echo "=== conformance EXIT=$rc"
if [ $rc -ne 0 ]; then fail=1; fi
run dep-guard python3 scripts/check_dep_guard.py .
run locale-parity python3 scripts/check_locale_parity.py --root . --strict
run a11y python3 scripts/check_a11y.py --root .
run routing-boundary python3 scripts/check_routing_boundary.py --root .
run sip-api python3 scripts/check_sip_api.py --root .
run ui-screens python3 scripts/check_ui_screens.py --root .
run ui-module python3 scripts/check_ui_module.py --root .
run engine-free python3 scripts/check_engine_free.py --root .
run engine-linphone python3 scripts/check_engine_linphone.py --root .
run testtags python3 scripts/check_testtags.py --root .
run fgs-types python3 scripts/check_foreground_service_types.py --root .
run push-android python3 scripts/check_push_android.py .
run sms-release-gate python3 scripts/check_sms_release_gate.py --root .
run event-stream-gate python3 scripts/check_event_stream_gate.py --root .
run ca-bundle python3 -I scripts/check_ca_bundle.py
run catalog-check python3 scripts/build_ui_catalog.py --root . --check
echo "SCRIPTS-BATTERY FAIL=$fail"
exit $fail
