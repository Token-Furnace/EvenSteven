#!/bin/bash
# Full local proof chain v3 on the builder for the #1055 merged tree (head 33233ebd9).
# Prints the tail of every step to stdout so the es-ship log is self-contained.
cd "$(dirname "$0")/.." || exit 1
mkdir -p scratch-1055
step() {
  local name=$1; shift
  "$@" > "scratch-1055/$name.log" 2>&1
  local rc=$?
  echo "##### $name EXIT=$rc"
  tail -25 "scratch-1055/$name.log"
  echo "##### end $name"
}

step assemble ./gradlew --offline --console=plain :app:assembleDebug
step badging bash -c 'A=$(command -v aapt2 || ls "$ANDROID_HOME"/build-tools/*/aapt2 2>/dev/null | tail -1); echo "aapt2=$A"; "$A" dump badging app/build/outputs/apk/debug/app-debug.apk | head -3; sha256sum app/build/outputs/apk/debug/app-debug.apk; stat -c "%s bytes" app/build/outputs/apk/debug/app-debug.apk'
step scripts bash scratch-1055/scripts-check.sh
step sms-targeted ./gradlew --offline --console=plain -PsmsRoleProof=true :app:testSmsRoleProofDebugUnitTest --tests '*FlightSmsRxReceiverExitTableTest*'
step sms-full ./gradlew --offline --console=plain -PsmsRoleProof=true :app:testSmsRoleProofDebugUnitTest
step unit-targeted ./gradlew --offline --console=plain :app:testDebugUnitTest --tests '*telecom*' --tests '*service*' --tests '*ui.settings*' --tests '*sms*'
step unit-full ./gradlew --offline --console=plain :app:testDebugUnitTest
step lint ./gradlew --offline --console=plain :app:lintDebug
