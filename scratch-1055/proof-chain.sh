#!/bin/bash
# Full local proof chain on the builder for the #1055 merged tree.
cd "$(dirname "$0")/.." || exit 1
mkdir -p scratch-1055
stamp() { echo "##### $1 EXIT=$2 at $(date -u +%H:%M:%SZ)"; }

bash scratch-1055/scripts-check.sh > scratch-1055/scripts-check.log 2>&1
stamp SCRIPTS $?

./gradlew --offline --console=plain -PsmsRoleProof=true :app:testSmsRoleProofDebugUnitTest --tests '*FlightSmsRxReceiverExitTableTest*' > scratch-1055/sms-targeted.log 2>&1
stamp SMS-TARGETED $?

./gradlew --offline --console=plain -PsmsRoleProof=true :app:testSmsRoleProofDebugUnitTest > scratch-1055/sms-full.log 2>&1
stamp SMS-FULL $?

./gradlew --offline --console=plain :app:testDebugUnitTest --tests '*telecom*' --tests '*service*' --tests '*ui.settings*' --tests '*sms*' > scratch-1055/unit-targeted.log 2>&1
stamp UNIT-TARGETED $?

./gradlew --offline --console=plain :app:testDebugUnitTest > scratch-1055/unit-full.log 2>&1
stamp UNIT-FULL $?

./gradlew --offline --console=plain :app:lintDebug > scratch-1055/lint.log 2>&1
stamp LINT $?
