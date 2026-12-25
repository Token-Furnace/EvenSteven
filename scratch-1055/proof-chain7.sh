#!/bin/bash
# Gradle proof chain on the #1055 merged tree (final head 7a635f237), using a private
# writable Gradle home + the shared dependency cache opened read-only (avoids the
# shared-daemon "/opt/compiler/gradle-home ... different lock options" conflict).
cd "$(dirname "$0")/.." || exit 1
export GRADLE_USER_HOME="$HOME/.gradle-1055"
mkdir -p "$GRADLE_USER_HOME"
if [ ! -e "$GRADLE_USER_HOME/wrapper" ]; then ln -s /opt/compiler/gradle-home/wrapper "$GRADLE_USER_HOME/wrapper" 2>/dev/null; fi
export GRADLE_RO_DEP_CACHE=/opt/compiler/gradle-home/caches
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
