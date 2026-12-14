#!/usr/bin/env bash
# Stage the JSON test dependency independently of the Gradle metadata cache.
set -euo pipefail
pins="$(dirname "$0")/json.sha256"
repo="${RUNNER_TEMP:?}/test-json"
mkdir "$repo"
while read -r digest path; do
    file="$repo/$path"
    mkdir -p "$(dirname "$file")"
    if ! curl --max-time 60 -fsS "https://repo.maven.apache.org/maven2/$path" -o "$file"; then
        curl --max-time 60 -fsS "https://maven-central.storage-download.googleapis.com/maven2/$path" -o "$file"
    fi
    printf '%s  %s\n' "$digest" "$file" | sha256sum --check
done < "$pins"
