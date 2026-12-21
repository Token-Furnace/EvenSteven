#!/bin/bash
# Second pass on emulator-5592: the app APK is already installed; only the
# rebuilt test APK is installed, then MoonshineProofTest runs.
set -u
A=/opt/android-sdk/platform-tools/adb
S=${SERIAL:-emulator-5592}
D=${DIR:-/tmp/es-ship/moonshine}
OUT=$D/out2
mkdir -p "$OUT"
$A -s "$S" wait-for-device || exit 2
$A -s "$S" logcat -c || true
echo "== install test"
$A -s "$S" install -r -d -t "$D/app-debug-androidTest.apk" || exit 4
echo "== network off"
$A -s "$S" shell cmd connectivity airplane-mode enable || true
sleep 2
if $A -s "$S" shell "ping -c1 -W2 8.8.8.8" >/dev/null 2>&1; then echo NET-STILL-UP; else echo NET-OFF; fi
echo "== run test"
$A -s "$S" shell am instrument -w -r \
  -e class org.evensteven.phone.proof.MoonshineProofTest \
  org.evensteven.phone.test/androidx.test.runner.AndroidJUnitRunner | tee "$OUT/instrument.txt"
echo "== collect"
$A -s "$S" logcat -d -s MOONSHINE-PROOF:I AndroidRuntime:E DEBUG:D System.err:W "*:S" > "$OUT/logcat.txt"
$A -s "$S" shell run-as org.evensteven.phone cat files/moonshine-proof/results.json > "$OUT/results.json" 2>"$OUT/runas.err" || true
$A -s "$S" shell cmd connectivity airplane-mode disable || true
echo "== done; evidence in $OUT"
