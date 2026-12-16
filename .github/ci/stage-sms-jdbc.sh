#!/usr/bin/env bash
# Only the SMS persistence JVM tests need the native JDBC driver.
set -euo pipefail
pins="$(dirname "$0")/sms-jdbc.sha256"
repo="${RUNNER_TEMP:?}/sms-jdbc"
mkdir "$repo"
while read -r digest path; do
    file="$repo/$path"
    mkdir -p "$(dirname "$file")"
    if ! curl --max-time 60 -fsS "https://repo.maven.apache.org/maven2/$path" -o "$file"; then
        curl --max-time 60 -fsS "https://maven-central.storage-download.googleapis.com/maven2/$path" -o "$file"
    fi
    printf '%s  %s\n' "$digest" "$file" | sha256sum --check
done < "$pins"
