#!/usr/bin/env bash
# R8 can discard Kotlin metadata and still return success (#1606).
# Stream the entire build log, including stderr, and preserve Gradle failures.
set -o pipefail
gradle "$@" 2>&1 | awk '
    { print; fflush() }
    tolower($0) ~ /r8: *(an error occurred when parsing|error parsing) kotlin metadata/ { failures++ }
    END {
        if (failures) {
            print "::error::R8 failed to parse Kotlin metadata (" failures " warnings, #1606)."
            exit 1
        }
    }
'
