#!/bin/bash
# Probe: private writable Gradle home + shared dependency cache opened read-only.
# Avoids the shared-daemon cache-lock conflict on /opt/compiler/gradle-home.
cd "$(dirname "$0")/.." || exit 1
export GRADLE_USER_HOME="$HOME/.gradle-1055"
mkdir -p "$GRADLE_USER_HOME"
if [ ! -e "$GRADLE_USER_HOME/wrapper" ]; then ln -s /opt/compiler/gradle-home/wrapper "$GRADLE_USER_HOME/wrapper" 2>/dev/null; fi
export GRADLE_RO_DEP_CACHE=/opt/compiler/gradle-home/caches
ls -la "$GRADLE_USER_HOME" | head -5
./gradlew --offline --console=plain --no-daemon :app:assembleDebug
echo "RO_PROBE_EXIT=$?"
