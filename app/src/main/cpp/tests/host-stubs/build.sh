#!/bin/sh
# Build and run the video_feedback.c host regression test with fake SDK .so
# stubs. No Android SDK, Gradle or network needed; plain host cc.
#
# Usage:
#   sh tests/host-stubs/build.sh [OUT_DIR]
#   SRC=/path/to/other/video_feedback.c sh tests/host-stubs/build.sh [OUT_DIR]
#
# OUT_DIR defaults to $TMPDIR/host-test (TMPDIR is the job temp in this seat)
# or <repo>/build/host-test. The test is run twice:
#   1. with the optional oRTP feature helper exported (helper path);
#   2. without it (the PayloadType feature-bit fallback path).
#
# The fake .so files export the 13 symbols load_symbols() requires plus the
# optional 14th; they are built from tests/host-stubs/*.c. A poisoned decoder
# makes fake remove_notify() abort, which is how the old #1095 code fails.

set -eu

HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../../../../../.." && pwd)
CPP=$REPO/app/src/main/cpp
SRC=${SRC:-$CPP/video_feedback.c}
OUT=${1:-${TMPDIR:-$REPO/build}/host-test}
CC=${CC:-cc}
CFLAGS=${CFLAGS:--std=c11 -Wall -Wextra -Werror -O1 -g}
INC="-I$HERE -I$CPP -I$REPO/engine-baresip/src/main/cpp"

mkdir -p "$OUT"

echo "video_feedback host test build"
echo "  source: $SRC"
echo "  output: $OUT"
echo "  cc:     $CC $CFLAGS"

# Shared fake registry/helpers; the test and the stub .so files all use it.
$CC $CFLAGS $INC -fPIC -shared -o "$OUT/libfakesdk_core.so" "$HERE/fake_core.c"

# Stub SDK libraries. Each exports the symbols load_symbols() looks up in that
# library; all link the shared core so the test and the stubs share state.
build_stub() {
	name=$1
	shift
	$CC $CFLAGS $INC -fPIC -shared -o "$OUT/$name" "$@" \
		-L"$OUT" -lfakesdk_core \
		-Wl,-soname,$name -Wl,-rpath,'$ORIGIN'
}

build_stub liblinphone.so "$HERE/liblinphone.c"
build_stub libmediastreamer2.so "$HERE/libmediastreamer2.c"
build_stub libortp.so "$HERE/libortp.c"
build_stub libbctoolbox.so "$HERE/libbctoolbox.c"

# Fallback path: same libortp without the optional
# rtp_session_avpf_payload_type_feature_enabled symbol, so video_feedback.c
# uses the verified PayloadType feature bit instead of the helper.
mkdir -p "$OUT/no-helper"
$CC $CFLAGS $INC -DFAKE_NO_FEATURE_HELPER -fPIC -shared \
	-o "$OUT/no-helper/libortp.so" "$HERE/libortp.c" \
	-L"$OUT" -lfakesdk_core \
	-Wl,-soname,libortp.so -Wl,-rpath,'$ORIGIN'
cp "$OUT/liblinphone.so" "$OUT/libmediastreamer2.so" "$OUT/libbctoolbox.so" "$OUT/no-helper/"
cp "$OUT/libfakesdk_core.so" "$OUT/no-helper/"

# The test binary links the core for registry access; the stub .so files are
# dlopened by video_feedback.c at LD_LIBRARY_PATH.
$CC $CFLAGS $INC "$HERE/../video_feedback_host_test.c" "$SRC" "$HERE/stub_log.c" \
	-L"$OUT" -lfakesdk_core -ldl -lpthread \
	-Wl,-rpath,"$OUT" -o "$OUT/vfb_test"

echo
echo "== run 1: helper path (14 symbols, including the optional oRTP helper) =="
set +e
LD_LIBRARY_PATH="$OUT" "$OUT/vfb_test"
status1=$?
echo
echo "== run 2: fallback path (no optional helper; struct feature bit) =="
LD_LIBRARY_PATH="$OUT/no-helper" "$OUT/vfb_test"
status2=$?
set -e

if [ "$status1" -ne 0 ] || [ "$status2" -ne 0 ]; then
	echo
	echo "RESULT: FAIL (helper=$status1 fallback=$status2)"
	exit 1
fi
echo
echo "RESULT: PASS (helper + fallback)"