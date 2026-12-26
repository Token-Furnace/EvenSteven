#!/bin/bash
# Gradle proof chain (--no-daemon: avoids the shared-daemon cache-lock conflict) on the #1055 merged tree, final head 7a635f237.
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

step sms-targeted ./gradlew --offline --console=plain --no-daemon -PsmsRoleProof=true :app:testSmsRoleProofDebugUnitTest --tests '*FlightSmsRxReceiverExitTableTest*'
step sms-full ./gradlew --offline --console=plain --no-daemon -PsmsRoleProof=true :app:testSmsRoleProofDebugUnitTest
step unit-targeted ./gradlew --offline --console=plain --no-daemon :app:testDebugUnitTest --tests '*telecom*' --tests '*service*' --tests '*ui.settings*' --tests '*sms*'
step unit-full ./gradlew --offline --console=plain --no-daemon :app:testDebugUnitTest
step lint ./gradlew --offline --console=plain --no-daemon :app:lintDebug
