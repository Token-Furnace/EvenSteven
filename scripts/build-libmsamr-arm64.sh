#!/usr/bin/env bash
set -euo pipefail

# Rebuild the vendored ARM64 AMR plugin (app/src/main/jniLibs/arm64-v8a/libmsamr.so)
# with a 16384-byte linker page size so the APK loads on 16 KiB Android devices.
# The previously checked-in binary (SHA-256 885b6669...07a915) was linked at
# 4 KiB (PT_LOAD p_align=4096) and is rejected there; the jniLibs copy now
# checked in is the graded 16 KiB rebuild (SHA-256 759c1e61...efdc78).
#
# Pinned inputs (Linphone SDK 5.4.129, tag peeled to 8121d3ba2e0e00a3a900d2efc5f2d3e2e235d665):
#   msamr           129fc98c04a5cd412d5393427d43b0b445263ead
#   mediastreamer2  96a95d82c6d6ac34f922be3abef5fcd7ac7204c1
#   ortp            298490d88d7e531631a69fde96b4856272feb378
#   bctoolbox       0fbb4ad2dda2bd62ffbad9928272b52a6aeba41f
#   opencore-amr    084d2a08e2bce13a27cb33f4b371030dab8c2460
#   vo-amrwbenc     986a52ced2a02511a3c250f101df18e7f7d36dde
# The last four (plus mediastreamer2) must already be built for arm64-v8a and
# installed under LINPHONE_ARM64_PREFIX (CMake configs for Mediastreamer2,
# OpenCoreAMRNB, OpenCoreAMRWB, VoAMRWBEnc). This script only rebuilds the
# msamr plugin itself, then grades the result before optional installation.
#
# Required environment:
#   ANDROID_NDK_HOME        NDK r27+ (source.properties Pkg.Revision major >= 27)
#   MSAMR_SRC               msamr source tree at the pinned commit above
#   LINPHONE_ARM64_PREFIX   arm64-v8a Linphone dependency install prefix
# Optional:
#   BASELINE_SO             .so to parity-check against (default: current jniLibs copy)
#   BUILD_DIR               cmake build dir (default: <mktemp -d>)
#   --install               copy the graded .so into app/src/main/jniLibs/arm64-v8a/
#                           (without it, this script never touches the repo tree; the
#                           regenerated binary is then committed deliberately by a human)
#
# Acceptance is grade parity, not byte equality with any earlier rebuild:
# PT_LOAD/RELRO 16K grade, identical DT_NEEDED/DT_SONAME, and the required
# AMR-NB/WB + plugin-init exports all preserved. See ALIGN16K.md.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
INSTALL=0
if (( $# > 1 )) || { (( $# == 1 )) && [[ "$1" != --install ]]; }; then
  echo "usage: $0 [--install]" >&2
  exit 2
fi
[ "${1:-}" = "--install" ] && INSTALL=1

: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to an NDK r27+ home}"
: "${MSAMR_SRC:?set MSAMR_SRC to the pinned msamr source tree}"
: "${LINPHONE_ARM64_PREFIX:?set LINPHONE_ARM64_PREFIX to the arm64 Linphone prefix}"
command -v cmake >/dev/null || { echo "error: cmake not on PATH" >&2; exit 1; }
command -v readelf >/dev/null || { echo "error: readelf not on PATH" >&2; exit 1; }

NDK_REVISION="$(awk -F'= *' '/^Pkg.Revision/{print $2}' "${ANDROID_NDK_HOME}/source.properties")"
NDK_MAJOR="${NDK_REVISION%%.*}"
case "${NDK_MAJOR}" in
  ''|*[!0-9]*)
    echo "error: cannot parse NDK revision '${NDK_REVISION:-unknown}' from ${ANDROID_NDK_HOME}/source.properties" >&2
    exit 1
    ;;
esac
if [ "${NDK_MAJOR}" -lt 27 ]; then
  echo "error: ANDROID_NDK_HOME must be NDK r27+ (found '${NDK_REVISION:-unknown}')" >&2
  exit 1
fi

# The plugin must be built for exactly the app's minSdk: a hardcoded
# ANDROID_PLATFORM silently drifts from app/build.gradle.kts.
APP_MIN_SDK="$(awk -F'= *' '/^[[:space:]]*minSdk[[:space:]]*=/{gsub(/[[:space:]]/, "", $2); print $2; exit}' "${ROOT_DIR}/app/build.gradle.kts")"
case "${APP_MIN_SDK}" in
  ''|*[!0-9]*)
    echo "error: cannot determine minSdk from ${ROOT_DIR}/app/build.gradle.kts" >&2
    exit 1
    ;;
esac
ANDROID_PLATFORM="android-${APP_MIN_SDK}"

MSAMR_PIN="129fc98c04a5cd412d5393427d43b0b445263ead"

# Exact-content proof, fail-closed for BOTH git checkouts and archive
# (non-git) trees: every covered file must match the committed manifest and
# no unknown files may exist under covered paths. A git HEAD check alone
# proves nothing about a tarball download, and proves nothing below about a
# dirty worktree -- the manifest covers both.
MANIFEST="${ROOT_DIR}/scripts/pins/msamr-${MSAMR_PIN}.manifest.json"
if [ ! -f "${MANIFEST}" ]; then
  echo "error: pin manifest missing: ${MANIFEST}" >&2
  exit 1
fi
if ! python3 "${ROOT_DIR}/scripts/verify-pin-manifest.py" "${MANIFEST}" "${MSAMR_SRC}"; then
  echo "error: MSAMR_SRC does not match pin manifest ${MANIFEST} (failing closed)" >&2
  exit 1
fi

# If the msamr tree is a git checkout, additionally enforce the pin exactly.
if [ -d "${MSAMR_SRC}/.git" ]; then
  MSAMR_HEAD="$(git -C "${MSAMR_SRC}" rev-parse HEAD)"
  if [ "${MSAMR_HEAD}" != "${MSAMR_PIN}" ]; then
    echo "error: MSAMR_SRC HEAD ${MSAMR_HEAD} != pinned ${MSAMR_PIN}" >&2
    exit 1
  fi
fi

BUILD_DIR="${BUILD_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/novadialer-msamr.XXXXXX")}"
mkdir -p "$BUILD_DIR"
BUILD_DIR="$(realpath "$BUILD_DIR")"
if [ -n "$(ls -A "$BUILD_DIR")" ]; then
  echo "error: use an empty BUILD_DIR to avoid stale CMake inputs" >&2
  exit 1
fi
echo "msamr build dir: ${BUILD_DIR}"

# Android links this plugin as a CMake MODULE. Set its page sizes and
# SONAME on that link command. Keep the baseline runtime dependencies
# even if the current NDK can optimize away some references.
# The codec find modules look under CMAKE_INSTALL_PREFIX. The Android
# toolchain also needs the prefix to be visible outside the sysroot.
MEDIASTREAMER2_DIR_ARGS=()
if [ -f "${LINPHONE_ARM64_PREFIX}/share/Mediastreamer2/cmake/Mediastreamer2Config.cmake" ]; then
  MEDIASTREAMER2_DIR_ARGS=(-DMediastreamer2_DIR="${LINPHONE_ARM64_PREFIX}/share/Mediastreamer2/cmake")
fi

# Linphone's Mediastreamer2Config includes its Targets file before
# find_dependency(Ortp/BCToolbox), so those targets must already exist.
PROJECT_INCLUDE="${BUILD_DIR}/msamr-prefix-prelude.cmake"
{
  echo "find_package(BCToolbox REQUIRED)"
  echo "find_package(Ortp REQUIRED)"
} > "${PROJECT_INCLUDE}"

cmake -S "${MSAMR_SRC}" -B "${BUILD_DIR}" \
  -DCMAKE_PROJECT_INCLUDE="${PROJECT_INCLUDE}" \
  -DCMAKE_FIND_ROOT_PATH_MODE_PACKAGE=BOTH \
  -DCMAKE_FIND_ROOT_PATH_MODE_LIBRARY=BOTH \
  -DCMAKE_FIND_ROOT_PATH_MODE_INCLUDE=BOTH \
  "${MEDIASTREAMER2_DIR_ARGS[@]}" \
  -DCMAKE_TOOLCHAIN_FILE="${ANDROID_NDK_HOME}/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM="${ANDROID_PLATFORM}" \
  -DCMAKE_PREFIX_PATH="${LINPHONE_ARM64_PREFIX}" \
  -DCMAKE_INSTALL_PREFIX="${LINPHONE_ARM64_PREFIX}" \
  -DCMAKE_BUILD_TYPE="${MSAMR_BUILD_TYPE:-Release}" \
  -DENABLE_NARROWBAND=ON \
  -DENABLE_WIDEBAND=ON \
  -DBUILD_SHARED_LIBS=ON \
  -DANDROID_STL=c++_shared \
  -DCMAKE_MODULE_LINKER_FLAGS="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -Wl,-soname,libmsamr.so -Wl,--no-as-needed -lc++_shared -lm -ldl -Wl,--as-needed"

cmake --build "${BUILD_DIR}" -j"$(nproc)"

CANDIDATE="${BUILD_DIR}/lib/mediastreamer2/plugins/libmsamr.so"
[ -f "${CANDIDATE}" ] || { echo "error: expected plugin not produced: ${CANDIDATE}" >&2; exit 1; }
BASELINE_SO="${BASELINE_SO:-${ROOT_DIR}/app/src/main/jniLibs/arm64-v8a/libmsamr.so}"

python3 - "${ROOT_DIR}/scripts/verify-16k-apk.py" "${CANDIDATE}" "${BASELINE_SO}" << 'PYEOF'
import hashlib, importlib.util, re, subprocess, sys

spec = importlib.util.spec_from_file_location("verify16k", sys.argv[1])
v = importlib.util.module_from_spec(spec); spec.loader.exec_module(v)
candidate, baseline = sys.argv[2], sys.argv[3]

def grade(path):
    data = open(path, "rb").read()
    return v.parse_elf(data[:262144], hashlib.sha256(data).hexdigest(), len(data))

def soname(path):
    out = subprocess.check_output(["readelf", "-dW", path], text=True)
    m = re.search(r"SONAME.*?\[([^]]+)\]", out)
    return m.group(1) if m else None

def needed(path):
    out = subprocess.check_output(["readelf", "-dW", path], text=True)
    return set(re.findall(r"NEEDED.*?\[([^]]+)\]", out))

def exports(path):
    out = subprocess.check_output(["readelf", "--dyn-syms", "-W", path], text=True)
    names = set()
    for line in out.splitlines():
        f = line.split()
        if len(f) >= 8 and re.fullmatch(r"\d+:", f[0]) and f[6] != "UND":
            names.add(f[7].split("@")[0])
    return names

g = grade(candidate)
print(f"candidate sha256={g['sha256']}")
print(f"PT_LOAD/RELRO 16K ok: {g.get('elf_16k_ok')} (max_pt_align={g.get('max_pt_load_align')})")
if g.get("machine") != 183 or not g.get("graded_16k"):
    sys.exit("error: expected an AArch64 ELF64 plugin")
if not g.get("elf_16k_ok"):
    sys.exit("error: candidate fails 16K PT_LOAD/RELRO grade; not installing")

required = {"libmsamr_init", "AMREncodeInit", "Decoder_Interface_init", "E_IF_init", "D_IF_init"}
# Strong check: every baseline export matching the AMR/plugin-init surface
# must survive in the candidate (superset of the fixed list above).
init_like = {n for n in exports(baseline)
             if re.search(r"(?i)(amr|msamr).*init|_if_(init|encode|decode|exit)|encoder_interface|decoder_interface", n)}
required |= init_like
missing = required - exports(candidate)
if missing:
    sys.exit(f"error: candidate lost required exports: {sorted(missing)}")
extra = exports(candidate) - exports(baseline)
print(f"required exports checked: {len(required)} (baseline init-like: {len(init_like)}); candidate-only exports: {sorted(extra)[:8]}")

if needed(candidate) != needed(baseline):
    sys.exit(f"error: DT_NEEDED differs\n  candidate: {sorted(needed(candidate))}\n"
             f"  baseline:  {sorted(needed(baseline))}")
print(f"DT_NEEDED parity ok: {sorted(needed(candidate))}")
if soname(candidate) != soname(baseline):
    sys.exit(f"error: DT_SONAME differs candidate={soname(candidate)!r} baseline={soname(baseline)!r}")
print(f"DT_SONAME parity ok: {soname(candidate)}")
print(f"required exports preserved: {sorted(required)}")
PYEOF

if [ "${INSTALL}" = "1" ]; then
  DEST="${ROOT_DIR}/app/src/main/jniLibs/arm64-v8a/libmsamr.so"
  cp "${CANDIDATE}" "${DEST}"
  echo "installed: ${DEST}"
  sha256sum "${DEST}"
else
  echo "graded candidate (not installed; rerun with --install to copy into jniLibs):"
  sha256sum "${CANDIDATE}"
fi
