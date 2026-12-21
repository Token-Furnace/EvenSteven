#!/usr/bin/env bash
# EvenSteven #834: host test for the native tap ring (app/src/main/cpp/tap_ring.c).
#
# The ring is plain C with C11 atomics, so it builds and runs on a normal Linux
# host - no Android device, no NDK. The Android .so itself is built by Gradle
# (see app/src/main/cpp/CMakeLists.txt) only for engine builds.
#
# Usage: scripts/test-tap-ring.sh [--tsan]
#   --tsan  build with ThreadSanitizer (needs a host with tsan support; ASLR is
#           disabled via setarch when available because tsan aborts otherwise)
set -euo pipefail
cd "$(dirname "$0")/.."
src=app/src/main/cpp
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
bin="$work/tap_ring_test"
cc="${CC:-cc}"
flags=(-std=c11 -Wall -Wextra -Werror -O2 -pthread)
runner=()
if [[ "${1:-}" == "--tsan" ]]; then
    flags=(-std=c11 -Wall -Wextra -O1 -g -fsanitize=thread -pthread)
    if command -v setarch >/dev/null 2>&1; then
        runner=(setarch "$(uname -m)" -R)
    fi
fi
"$cc" "${flags[@]}" -o "$bin" "$src/tests/tap_ring_test.c" "$src/tap_ring.c"
"${runner[@]}" "$bin"
