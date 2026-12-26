#!/usr/bin/env bash
set -euo pipefail

# Build the G.729 plugin libmsbcg729.so for the prebuilt Linphone SDK.
#
# Belledonne Communications publishes no SDK binary with G.729, so that nobody
# bundles the GPL codec in a closed app by accident:
#   linphone-developers mailing list, 2022-11-29 (link in linphone-patch/README.md)
# The published SDK still knows the G.729 payload type (RFC 3551 section 4.5.6)
# and its offer/answer rules. Only the codec is missing. This script compiles
# Belledonne's own, unmodified sources and links them against the libraries of
# the published AAR; no part of the SDK is rebuilt.
#
#   bcg729 1.1.2  https://github.com/BelledonneCommunications/bcg729       GPL-3.0-or-later
#   g729.c        https://github.com/BelledonneCommunications/linphone-sdk AGPL-3.0-or-later
#
# The F-Droid build does not use this: its recipe builds the SDK from source with
# the official switch -DENABLE_G729=ON.
#
# Required environment:
#   ANDROID_NDK_HOME  NDK r27+
#   BCG729_SRC        bcg729 tree at BCG729_COMMIT
#   LINPHONE_SDK_SRC  linphone-sdk tree (headers and g729.c); any version whose
#                     g729.c has G729_C_SHA256
#   LINPHONE_AAR      linphone-sdk-android AAR of the same SDK version
# Optional:
#   --install         copy the checked libraries into app/src/main/jniLibs/
#
# No network is used. Works offline on a builder.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BCG729_COMMIT="fb195811fe630415c9bf433c0c0bebde14314ff2" # tag 1.1.2
G729_C_SHA256="8e5af2679daef4cff32a4b23bd0826464ce36f15221a92aa6c6a870d0fa808a5"
ABIS=(arm64-v8a armeabi-v7a x86_64)

INSTALL=0
if (( $# > 1 )) || { (( $# == 1 )) && [[ "$1" != --install ]]; }; then
  echo "usage: $0 [--install]" >&2
  exit 2
fi
[ "${1:-}" = "--install" ] && INSTALL=1

: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to an NDK r27+ home}"
: "${BCG729_SRC:?set BCG729_SRC to the bcg729 tree at ${BCG729_COMMIT}}"
: "${LINPHONE_SDK_SRC:?set LINPHONE_SDK_SRC to the linphone-sdk source tree}"
: "${LINPHONE_AAR:?set LINPHONE_AAR to the linphone-sdk-android AAR}"
BCG729_SRC="$(realpath "$BCG729_SRC")"
LINPHONE_SDK_SRC="$(realpath "$LINPHONE_SDK_SRC")"
LINPHONE_AAR="$(realpath "$LINPHONE_AAR")"
CMAKE="${CMAKE:-$(command -v cmake)}"
MAKE_PROGRAM="${MAKE_PROGRAM:-$(command -v ninja)}"

python3 "${ROOT_DIR}/scripts/verify-pin-manifest.py" \
  "${ROOT_DIR}/scripts/pins/bcg729-${BCG729_COMMIT}.manifest.json" "$BCG729_SRC"
FILTER="${LINPHONE_SDK_SRC}/mediastreamer2/src/audiofilters/g729.c"
echo "${G729_C_SHA256}  ${FILTER}" | sha256sum --check --quiet

# Built for exactly the app's minSdk, like the AMR plugin.
APP_MIN_SDK="$(awk -F'= *' '/^[[:space:]]*minSdk[[:space:]]*=/{gsub(/[[:space:]]/, "", $2); print $2; exit}' "${ROOT_DIR}/app/build.gradle.kts")"
[[ "$APP_MIN_SDK" =~ ^[0-9]+$ ]] || { echo "error: no minSdk in app/build.gradle.kts" >&2; exit 1; }

WORK="$(mktemp -d "${TMPDIR:-/tmp}/evensteven-msbcg729.XXXXXX")"
unzip -q "$LINPHONE_AAR" 'jni/*' -d "$WORK/aar"

# Hardening: apply the payload-length guard to a copy of the decoder
# filter (the pinned original above is verified first and left untouched).
mkdir -p "$WORK/patch-tree/mediastreamer2/src/audiofilters"
cp "${FILTER}" "$WORK/patch-tree/mediastreamer2/src/audiofilters/g729.c"
patch --no-backup-if-mismatch -p1 -d "$WORK/patch-tree" \
  < "${ROOT_DIR}/linphone-patch/msbcg729/g729-payload-guard.patch"
G729_C_SRC="$WORK/patch-tree/mediastreamer2/src/audiofilters/g729.c"
BIN="$(echo "${ANDROID_NDK_HOME}"/toolchains/llvm/prebuilt/*/bin)"

for abi in "${ABIS[@]}"; do
  "$CMAKE" -G Ninja -DCMAKE_MAKE_PROGRAM="$MAKE_PROGRAM" \
    -S "${ROOT_DIR}/linphone-patch/msbcg729" -B "$WORK/$abi" \
    -DCMAKE_TOOLCHAIN_FILE="${ANDROID_NDK_HOME}/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" -DANDROID_PLATFORM="android-${APP_MIN_SDK}" -DANDROID_STL=none \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_C_FLAGS="-ffile-prefix-map=${BCG729_SRC}=bcg729 -ffile-prefix-map=${LINPHONE_SDK_SRC}=linphone-sdk -ffile-prefix-map=${WORK}/patch-tree=linphone-sdk -ffile-prefix-map=${ROOT_DIR}=evensteven" \
    -DBCG729_SRC="$BCG729_SRC" -DSDK_SRC="$LINPHONE_SDK_SRC" -DSDK_LIBS="$WORK/aar/jni/$abi" -DG729_C_SRC="$G729_C_SRC" >"$WORK/$abi.log" 2>&1 \
    || { tail -30 "$WORK/$abi.log" >&2; exit 1; }
  "$CMAKE" --build "$WORK/$abi" --target msbcg729 >>"$WORK/$abi.log" 2>&1 \
    || { tail -30 "$WORK/$abi.log" >&2; exit 1; }
  so="$WORK/$abi/libmsbcg729.so"
  "$BIN/llvm-strip" --strip-all "$so"

  exports="$("$BIN/llvm-nm" -D --defined-only --format=just-symbols "$so")"
  [ "$exports" = "libmsbcg729_init" ] || { echo "error: $abi exports: $exports" >&2; exit 1; }
  if [ "$abi" != armeabi-v7a ]; then
    if "$BIN/llvm-readelf" -lW "$so" | awk '$1=="LOAD" && $NF!="0x4000"{bad=1} END{exit !bad}'; then
      echo "error: $abi is not 16 KiB aligned" >&2
      exit 1
    fi
  fi
  echo "$abi bytes=$(stat -c %s "$so") sha256=$(sha256sum "$so" | cut -d' ' -f1)"
  if [ "$INSTALL" = 1 ]; then
    mkdir -p "${ROOT_DIR}/app/src/main/jniLibs/$abi"
    cp "$so" "${ROOT_DIR}/app/src/main/jniLibs/$abi/libmsbcg729.so"
  fi
done
echo "work folder: $WORK"
