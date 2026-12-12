#!/usr/bin/env bash
# Build a clean, pinned Linphone 5.4.129 arm64-v8a dependency prefix for the
# NovaDialer AMR plugin (scripts/build-libmsamr-arm64.sh), entirely offline.
#
# Nothing is taken from installed SDKs or dirty worktrees: every component is
# extracted with `git archive <pinned-commit>` from an explicit local Linphone
# superproject checkout, after verifying each module's HEAD equals its pin and
# (unless --allow-dirty is given) that the module has no tracked modifications.
#
# Usage:
#   scripts/build-clean-linphone-prefix.sh \
#       --linphone-dir /path/to/linphone-sdk-5.4.129 \
#       --ndk-dir      /path/to/android-ndk-r30 \
#       --prefix       /path/to/output-prefix \
#       --work-dir     /path/to/scratch \
#       [--jobs N] [--allow-dirty]
#
# Environment equivalents: LINPHONE_DIR, ANDROID_NDK_HOME, CLEAN_PREFIX,
# CLEAN_WORK_DIR, BUILD_JOBS. Flags win over environment.
# Prerequisites: bash, git, tar, python3, CMake >= 3.22, NDK r27+ (r30 proven).
# No network access is used or required.
set -euo pipefail

LINPHONE_DIR="${LINPHONE_DIR:-}"; NDK_DIR="${ANDROID_NDK_HOME:-}"
PREFIX="${CLEAN_PREFIX:-}"; WORK_DIR="${CLEAN_WORK_DIR:-}"
JOBS="${BUILD_JOBS:-}"; ALLOW_DIRTY=0
while [ $# -gt 0 ]; do case "$1" in
  --linphone-dir) LINPHONE_DIR="$2"; shift 2;;
  --ndk-dir) NDK_DIR="$2"; shift 2;;
  --prefix) PREFIX="$2"; shift 2;;
  --work-dir) WORK_DIR="$2"; shift 2;;
  --jobs) JOBS="$2"; shift 2;;
  --allow-dirty) ALLOW_DIRTY=1; shift;;
  *) echo "unknown argument: $1" >&2; exit 2;;
esac; done
[ -n "$LINPHONE_DIR" ] && [ -n "$NDK_DIR" ] && [ -n "$PREFIX" ] && [ -n "$WORK_DIR" ] || {
  echo "error: --linphone-dir, --ndk-dir, --prefix and --work-dir are required" >&2; exit 2; }
if [ -z "$JOBS" ]; then JOBS="$(nproc 2>/dev/null || echo 2)"; [ "$JOBS" -gt 4 ] && JOBS=4; fi
case "$JOBS" in ''|*[!0-9]*) echo "error: --jobs must be a positive integer" >&2; exit 2;; esac
[ "$JOBS" -ge 1 ] || { echo "error: --jobs must be >= 1" >&2; exit 2; }
for t in git tar python3 cmake; do command -v "$t" >/dev/null || { echo "error: required tool not on PATH: $t" >&2; exit 1; }; done
[ -d "$LINPHONE_DIR" ] || { echo "error: linphone dir not found: $LINPHONE_DIR" >&2; exit 1; }
[ -d "$NDK_DIR" ] || { echo "error: NDK dir not found: $NDK_DIR" >&2; exit 1; }
NDK_REV="$(awk -F'= *' '/^Pkg.Revision/{print $2}' "$NDK_DIR/source.properties" 2>/dev/null || true)"
case "${NDK_REV%%.*}" in ''|*[!0-9]*) echo "error: cannot parse NDK revision '${NDK_REV:-unknown}'" >&2; exit 1;; esac
[ "${NDK_REV%%.*}" -ge 27 ] || { echo "error: NDK r27+ required (found $NDK_REV)" >&2; exit 1; }
[ -f "$NDK_DIR/sources/android/cpufeatures/cpu-features.c" ] || {
  echo "error: NDK cpufeatures source missing under $NDK_DIR/sources/android/cpufeatures" >&2; exit 1; }
# A previously populated prefix or CMake cache can mask missing dependencies.
LINPHONE_DIR="$(realpath "$LINPHONE_DIR")"
NDK_DIR="$(realpath "$NDK_DIR")"
PREFIX="$(realpath -m "$PREFIX")"
WORK_DIR="$(realpath -m "$WORK_DIR")"
for dir in "$PREFIX" "$WORK_DIR"; do
  case "$dir/" in
    "$LINPHONE_DIR/"*|"$NDK_DIR/"*)
      echo "error: output directories must be outside the source and NDK trees" >&2
      exit 1;;
  esac
  if [ -e "$dir" ] && { [ ! -d "$dir" ] || [ -n "$(ls -A "$dir")" ]; }; then
    echo "error: select an empty directory for clean output: $dir" >&2
    exit 1
  fi
done
if [[ "$PREFIX/" == "$WORK_DIR/"* || "$WORK_DIR/" == "$PREFIX/"* ]]; then
  echo "error: keep --prefix and --work-dir separate" >&2
  exit 1
fi
APP_GRADLE="$(dirname "$0")/../app/build.gradle.kts"
APP_MIN_SDK="$(awk '/^[[:space:]]*minSdk[[:space:]]*=/ { print $3; exit }' "$APP_GRADLE")"
[[ "$APP_MIN_SDK" =~ ^[0-9]+$ ]] || { echo "error: expected a numeric minSdk" >&2; exit 1; }

# module-relative-path:pin (Linphone 5.4.129)
MODULES=(
  "bctoolbox 0fbb4ad2dda2bd62ffbad9928272b52a6aeba41f"
  "ortp 298490d88d7e531631a69fde96b4856272feb378"
  "mediastreamer2 96a95d82c6d6ac34f922be3abef5fcd7ac7204c1"
  "msamr 129fc98c04a5cd412d5393427d43b0b445263ead"
  "external/opencore-amr 084d2a08e2bce13a27cb33f4b371030dab8c2460"
  "external/vo-amrwbenc 986a52ced2a02511a3c250f101df18e7f7d36dde"
  "external/decaf e5cc6240690d3ffdfcbdb1e4e851954b789cd5d9"
  "external/mbedtls 7cbc810e5645e16206555343deb2e9263c0f3750"
  "external/srtp 930ec54bf0c5b63b7e319d8551028af897127f8c"
)
mkdir -p "$WORK_DIR/src" "$WORK_DIR/logs" "$PREFIX"
echo "== verifying pinned modules under $LINPHONE_DIR"
for entry in "${MODULES[@]}"; do
  mod="${entry%% *}"; pin="${entry##* }"
  d="$LINPHONE_DIR/$mod"
  [ -d "$d" ] || { echo "error: module missing: $mod ($d)" >&2; exit 1; }
  head="$(git -C "$d" rev-parse HEAD 2>/dev/null || true)"
  [ "$head" = "$pin" ] || { echo "error: $mod HEAD ${head:-unreadable} != pinned $pin" >&2; exit 1; }
  dirty="$(git -C "$d" status --porcelain --untracked-files=no)"
  if [ -n "$dirty" ]; then
    if [ "$ALLOW_DIRTY" = 1 ]; then echo "warning: $mod has tracked modifications (ignored; building from pinned objects):"; echo "$dirty" | head -5
    else echo "error: $mod has tracked modifications (fail closed; use --allow-dirty to build from pinned objects anyway):" >&2; echo "$dirty" | head -5 >&2; exit 1; fi
  fi
  dest="$WORK_DIR/src/$mod"; mkdir -p "$dest"
  git -C "$d" archive "$pin" | tar -x -C "$dest"
  echo "  $mod @ ${pin:0:12} extracted"
done
# mbedtls framework submodule: archive its gitlink commit from the submodule repo.
MB="$LINPHONE_DIR/external/mbedtls"
FW_PIN="$(git -C "$MB" ls-tree HEAD framework | awk '{print $3}')"
[ -n "$FW_PIN" ] || { echo "error: mbedtls framework gitlink not found" >&2; exit 1; }
mkdir -p "$WORK_DIR/src/external/mbedtls/framework"
if ! git -C "$MB/framework" archive "$FW_PIN" 2>/dev/null | tar -x -C "$WORK_DIR/src/external/mbedtls/framework"; then
  echo "error: cannot archive mbedtls framework $FW_PIN from $MB/framework (run: git submodule update --init framework)" >&2; exit 1
fi
echo "  external/mbedtls/framework @ ${FW_PIN:0:12} extracted"

export PATH="$(dirname "$(command -v cmake)"):$PATH"
# Newer Clang versions added these diagnostics. Older NDKs reject the
# unknown warning switches when a dependency builds with -Werror.
clang_bins=("$NDK_DIR"/toolchains/llvm/prebuilt/*/bin/clang)
if (( ${#clang_bins[@]} != 1 )) || [[ ! -x "${clang_bins[0]}" ]]; then
  echo "error: expected one NDK clang executable" >&2
  exit 1
fi
warning_flags() {
  local language="$1" diagnostic
  shift
  for diagnostic in "$@"; do
    if "${clang_bins[0]}" -x "$language" -Werror -fsyntax-only "-W$diagnostic" /dev/null >/dev/null 2>&1; then
      printf ' -Wno-error=%s' "$diagnostic"
    fi
  done
}
default_c_flags="$(warning_flags c default-const-init-var-unsafe unterminated-string-initialization)"
default_cxx_flags="$(warning_flags c++ default-const-init-var-unsafe)"
TC=(-DCMAKE_TOOLCHAIN_FILE="$NDK_DIR/build/cmake/android.toolchain.cmake"
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM="android-$APP_MIN_SDK" -DANDROID_STL=c++_shared
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX="$PREFIX"
    -DCMAKE_FIND_ROOT_PATH_MODE_PACKAGE=BOTH -DCMAKE_FIND_ROOT_PATH_MODE_LIBRARY=BOTH
    -DCMAKE_FIND_ROOT_PATH_MODE_INCLUDE=BOTH -DCMAKE_PREFIX_PATH="$PREFIX"
    -DCMAKE_CXX_FLAGS="${CMAKE_CXX_FLAGS:-$default_cxx_flags}")
build() { # name extra-cmake-args...
  local n="$1"; shift; local logn="${n##*/}"
  local flags="${CMAKE_C_FLAGS:-$default_c_flags}"
  if [[ "$n" == mediastreamer2 ]]; then
    flags+=" -I\"$WORK_DIR/src/mediastreamer2/src/android\""
  fi
  echo "== build $n (jobs $JOBS)"
  cmake -S "$WORK_DIR/src/$n" -B "$WORK_DIR/build-$n" "${TC[@]}" -DCMAKE_C_FLAGS="$flags" "$@" \
    > "$WORK_DIR/logs/$logn-configure.log" 2>&1 || { echo "error: $n configure failed; see $WORK_DIR/logs/$logn-configure.log" >&2; tail -5 "$WORK_DIR/logs/$logn-configure.log" >&2; exit 1; }
  cmake --build "$WORK_DIR/build-$n" -j "$JOBS" > "$WORK_DIR/logs/$logn-build.log" 2>&1 || { echo "error: $n build failed; see $WORK_DIR/logs/$logn-build.log" >&2; grep -m3 'error:' "$WORK_DIR/logs/$logn-build.log" >&2; exit 1; }
  cmake --install "$WORK_DIR/build-$n" > "$WORK_DIR/logs/$logn-install.log" 2>&1 || { echo "error: $n install failed" >&2; exit 1; }
}
build external/decaf
build external/mbedtls -DENABLE_TESTING=OFF -DENABLE_PROGRAMS=OFF -DENABLE_SSE2=OFF
# cpu_features: NDK-bundled source (Linphone publishes no pin locally), packaged as CpuFeatures.
echo "== build cpu-features (from NDK sources)"
mkdir -p "$WORK_DIR/cpufeatures-src"
cat > "$WORK_DIR/cpufeatures-src/CMakeLists.txt" <<EOF
cmake_minimum_required(VERSION 3.22)
project(CpuFeatures C)
add_library(cpu_features STATIC "$NDK_DIR/sources/android/cpufeatures/cpu-features.c")
target_include_directories(cpu_features PUBLIC \${CMAKE_INSTALL_PREFIX}/include)
install(TARGETS cpu_features ARCHIVE DESTINATION lib)
install(FILES "$NDK_DIR/sources/android/cpufeatures/cpu-features.h" DESTINATION include)
file(WRITE \${CMAKE_CURRENT_BINARY_DIR}/CpuFeaturesConfig.cmake "
add_library(CpuFeatures::cpu_features STATIC IMPORTED GLOBAL)
set_target_properties(CpuFeatures::cpu_features PROPERTIES IMPORTED_LOCATION \${CMAKE_INSTALL_PREFIX}/lib/libcpu_features.a INTERFACE_INCLUDE_DIRECTORIES \${CMAKE_INSTALL_PREFIX}/include)
set(CpuFeatures_TARGET CpuFeatures::cpu_features)
set(CpuFeatures_FOUND TRUE)
")
install(FILES \${CMAKE_CURRENT_BINARY_DIR}/CpuFeaturesConfig.cmake DESTINATION share/CpuFeatures/cmake)
EOF
cmake -S "$WORK_DIR/cpufeatures-src" -B "$WORK_DIR/build-cpufeatures" "${TC[@]}" > "$WORK_DIR/logs/cpufeatures-configure.log" 2>&1
cmake --build "$WORK_DIR/build-cpufeatures" -j "$JOBS" >> "$WORK_DIR/logs/cpufeatures-configure.log" 2>&1
cmake --install "$WORK_DIR/build-cpufeatures" >> "$WORK_DIR/logs/cpufeatures-configure.log" 2>&1
build external/srtp -DENABLE_TESTING=OFF -DENABLE_OPENSSL=OFF -DBUILD_SHARED_LIBS=OFF
build bctoolbox -DENABLE_MBEDTLS=ON -DENABLE_DECAF=ON -DENABLE_STRICT=OFF -DENABLE_TESTS_COMPONENT=OFF -DENABLE_UNIT_TESTS=OFF -DBUILD_SHARED_LIBS=ON
build ortp -DENABLE_DOC=OFF -DENABLE_STRICT=OFF -DENABLE_UNIT_TESTS=OFF -DBUILD_SHARED_LIBS=ON
build mediastreamer2 -DENABLE_DOC=OFF -DENABLE_STRICT=OFF -DENABLE_TOOLS=OFF -DENABLE_UNIT_TESTS=OFF \
  -DENABLE_VIDEO=OFF -DENABLE_BV16=OFF -DENABLE_G729=OFF -DENABLE_GSM=OFF -DENABLE_OPUS=OFF \
  -DENABLE_SPEEX_CODEC=OFF -DENABLE_SPEEX_DSP=OFF -DENABLE_MKV=OFF -DENABLE_JPEG=OFF \
  -DENABLE_SOUND=ON -DENABLE_ANDROIDSND=ON -DENABLE_OPENSLES=ON -DENABLE_SRTP=ON -DENABLE_ZRTP=OFF \
  -DBUILD_SHARED_LIBS=ON
# Static AMR codecs: source lists parsed from upstream Makefile.am files,
# honoring their directory-specific documented exclusions.
echo "== build static AMR codecs (opencore-amrnb/-amrwb, vo-amrwbenc)"
python3 - "$WORK_DIR" <<'PYEOF'
import re, sys
from pathlib import Path
W = Path(sys.argv[1]); OC = W/"src/external/opencore-amr"; AMR = OC/"opencore/codecs_v2/audio/gsm_amr"
varmap = {"DEC_SRC_DIR": "amr_nb/dec/src", "ENC_SRC_DIR": "amr_nb/enc/src", "COMMON_SRC_DIR": "amr_nb/common/src"}
def nb_sources():
    mk = (OC/"amrnb/Makefile.am").read_text()
    excl = {(m.group(1), m.group(2)) for m in re.finditer(r"#\s*\$\((DEC_SRC_DIR|ENC_SRC_DIR|COMMON_SRC_DIR)\)/([\w.]+)", mk)}
    out = []
    for m in re.finditer(r"\$\((DEC_SRC_DIR|ENC_SRC_DIR|COMMON_SRC_DIR)\)/([\w.]+)", mk):
        if (m.group(1), m.group(2)) in excl: continue
        rel = varmap[m.group(1)] + "/" + m.group(2)
        if rel not in out: out.append(rel)
    return out
def wb_sources():
    mk = (OC/"amrwb/Makefile.am").read_text()
    return ["amr_wb/dec/src/" + m.group(1) for m in re.finditer(r"\$\(DEC_SRC_DIR\)/([\w.]+)", mk)
            if m.group(1) != "decoder_amr_wb.cpp"]  # excluded per Makefile.am comment
vo = W/"src/external/vo-amrwbenc"
vo_src = sorted(str(p) for p in (vo/"amrwbenc").rglob("*.c") if "SampleCode" not in str(p)) \
       + sorted(str(p) for p in (vo/"common").rglob("*.c"))
def q(items, base): return " ".join(f'"{base}/{i}"' for i in items)
d = W/"codecs-src"; d.mkdir(exist_ok=True)
(d/"CMakeLists.txt").write_text(f'''cmake_minimum_required(VERSION 3.22)
project(codecs LANGUAGES C CXX)
set(OC "{OC}")
set(AMR "{AMR}")
file(GLOB_RECURSE _hdrs LIST_DIRECTORIES true "${{AMR}}/*.h" "{vo}/*.h")
set(_dirs "")
foreach(_h ${{_hdrs}})
  get_filename_component(_d "${{_h}}" DIRECTORY)
  list(APPEND _dirs "${{_d}}")
endforeach()
list(REMOVE_DUPLICATES _dirs)
include_directories(${{_dirs}} "${{OC}}/oscl")
add_library(opencore-amrnb STATIC {q(nb_sources(), AMR)} "${{OC}}/amrnb/wrapper.cpp")
target_include_directories(opencore-amrnb PUBLIC "${{OC}}/amrnb" "${{OC}}/oscl")
target_include_directories(opencore-amrnb PRIVATE "${{AMR}}/amr_nb/dec/src" "${{AMR}}/amr_nb/common/include" "${{AMR}}/amr_nb/dec/include" "${{AMR}}/common/dec/include" "${{AMR}}/amr_nb/enc/src")
set_target_properties(opencore-amrnb PROPERTIES CXX_STANDARD 11)
add_library(opencore-amrwb STATIC {q(wb_sources(), AMR)} "${{OC}}/amrwb/wrapper.cpp")
target_include_directories(opencore-amrwb PUBLIC "${{OC}}/amrwb" "${{OC}}/oscl")
target_include_directories(opencore-amrwb PRIVATE "${{AMR}}/amr_wb/dec/src" "${{AMR}}/amr_wb/dec/include" "${{AMR}}/common/dec/include")
set_target_properties(opencore-amrwb PROPERTIES CXX_STANDARD 11)
add_library(vo-amrwbenc STATIC "{vo}/wrapper.c" {" ".join(chr(34)+s+chr(34) for s in vo_src)})
target_include_directories(vo-amrwbenc PUBLIC "{vo}")
target_include_directories(vo-amrwbenc BEFORE PRIVATE "{vo}/amrwbenc/inc" "{vo}/amrwbenc/src" "{vo}/common/inc" "{vo}/common/src")
install(TARGETS opencore-amrnb opencore-amrwb vo-amrwbenc ARCHIVE DESTINATION lib)
install(DIRECTORY "${{OC}}/amrnb/" DESTINATION include/opencore-amrnb FILES_MATCHING PATTERN "*.h")
install(DIRECTORY "${{OC}}/amrwb/" DESTINATION include/opencore-amrwb FILES_MATCHING PATTERN "*.h")
install(DIRECTORY "{vo}/" DESTINATION include/vo-amrwbenc FILES_MATCHING PATTERN "*.h")
''')
print("codec wrapper generated")
PYEOF
cmake -S "$WORK_DIR/codecs-src" -B "$WORK_DIR/build-codecs" "${TC[@]}" > "$WORK_DIR/logs/codecs-configure.log" 2>&1 \
  || { echo "error: codecs configure failed" >&2; exit 1; }
cmake --build "$WORK_DIR/build-codecs" -j "$JOBS" > "$WORK_DIR/logs/codecs-build.log" 2>&1 \
  || { echo "error: codecs build failed" >&2; grep -m3 'error:' "$WORK_DIR/logs/codecs-build.log" >&2; exit 1; }
cmake --install "$WORK_DIR/build-codecs" > "$WORK_DIR/logs/codecs-install.log" 2>&1
# vo headers live flat in several dirs; install the full flat set for FindVoAMRWBEnc.
python3 - "$PREFIX" "$WORK_DIR/src/external/vo-amrwbenc" <<'PYEOF'
import shutil, sys
from pathlib import Path
prefix, src = Path(sys.argv[1]), Path(sys.argv[2])
dst = prefix/"include/vo-amrwbenc"; dst.mkdir(parents=True, exist_ok=True)
for h in src.rglob("*.h"):
    if "SampleCode" not in str(h): shutil.copy(h, dst/h.name)
PYEOF
for f in libmediastreamer2.so libortp.so libbctoolbox.so libopencore-amrnb.a libopencore-amrwb.a libvo-amrwbenc.a; do
  f="lib/$f"
  [ -f "$PREFIX/$f" ] || { echo "error: expected artifact missing from prefix: $f" >&2; exit 1; }
done
echo "== clean prefix ready: $PREFIX"
ls "$PREFIX/lib"
