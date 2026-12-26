#!/usr/bin/env bash
# Fill app/npu-captions from nothing (EvenSteven #834): the live caption engine
# that every app build needs, except -PengineFree and F-Droid. Runs on a Linux
# machine with the Android SDK/NDK.
#
# What it produces (OUTDIR):
#   OUTDIR/sherpa-qnn.aar  stock sherpa-onnx 2.0.4 AAR whose arm64-v8a
#                          libsherpa-onnx-jni.so is replaced by the freshly
#                          built, stripped QNN library (release pin below)
#   OUTDIR/libs/libQnn{Htp,System,HtpV79Skel,HtpV79Stub}.so  the four pinned
#                          Qualcomm runtime libraries (qnn-runtime 2.51.0)
#   OUTDIR/NOTICE.txt      Qualcomm's notice file from the same package
#
# Pins (verified 2026-12-23 es-ship run, recipe/native2.log):
#   sherpa source   v2.0.4 = commit 4d40f91e0ddedf4bc7937aee5a2ca5862785a745
#   stock AAR       sha256 0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087
#   onnxruntime a   sha256 2d11e99f3c790b04fa1ceb5041bc73c5aa504b58ae7b649dffef4a0853b39279
#   qnn-runtime AAR sha256 6388face1d5aa5e8958d745e5a547e92b5bec6fc332dfb1b438b1e17ffa02861
#   NDK             30.0.16248370 (exact revision pinned, see native2.log)
#   cmake           3.31.6 (SDK cmake of the reference run)
# Every download is hash-checked and fails closed; the Qualcomm headers are
# read by range requests (recipe/hdr.py logic) and every extracted header is
# checked against scripts/sherpa-qnn-headers.sha256 (committed next to this
# script). Downloaded Qualcomm files stay in the work dir, never in the repo.
#
# Usage: build-sherpa-qnn.sh [OUTDIR] [--print-only]
#   OUTDIR        default: app/npu-captions of this checkout, where Gradle looks
#   --print-only  print the SHA-256 of the results without failing on a pin
#                 mismatch (first run records the hashes)
# Env: ANDROID_HOME (SDK) with ndk/30.0.16248370, else ANDROID_NDK_HOME,
#      SHERPA_QNN_WORK (default: a fresh folder under ${TMPDIR:-/tmp}, about 2 GB)
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PIN_HEADERS="$ROOT_DIR/scripts/sherpa-qnn-headers.sha256"
PIN_STOCK_AAR=0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087
PIN_ONNX_A=2d11e99f3c790b04fa1ceb5041bc73c5aa504b58ae7b649dffef4a0853b39279
PIN_QNN_AAR=6388face1d5aa5e8958d745e5a547e92b5bec6fc332dfb1b438b1e17ffa02861
PIN_QNN_NOTICE=0c5e8aad3506d0ab881cabaf0dae8de64e1784dc1ee6c873caf24a78fbf01924
PIN_SHERPA_COMMIT=4d40f91e0ddedf4bc7937aee5a2ca5862785a745
PIN_NDK=30.0.16248370
PIN_CMAKE=3.31.6
# Release pin of the produced folder: sherpa-qnn.aar must hash to this.
PIN_SHERPA_QNN_AAR=ba75f2273ba0fa8716d27c72a49a49d1d300bc8fa95354a7db01d6870cdf1074
# The four Qualcomm runtime libraries (app/build.gradle.kts nemotronNpuLibShas).
declare -A PIN_LIBQNN=(
  [libQnnHtp.so]=ebf19c66128da2169176d298b30fcd149d14e2d03f96e629538e26f56b7e2d7d
  [libQnnSystem.so]=460e782ff0d4de0ff89e1fbf2f4d8a7f96a0b86203d1de0b6db7413d37bc90af
  [libQnnHtpV79Skel.so]=43c87a5df1e970ba3e518b9ee33962036dd111ac9331dea6be154d8ff460ede8
  [libQnnHtpV79Stub.so]=21ea3c0d52646332c2312129a90014ed3e6255d198a0109e9c991dd4bacaecf7
)
URL_SHERPA_SRC=https://github.com/k2-fsa/sherpa-onnx.git
URL_STOCK_AAR=https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar
URL_ONNX_ZIP=https://github.com/csukuangfj/onnxruntime-libs/releases/download/v1.28.2/onnxruntime-android-arm64-v8a-static_lib-1.28.2.zip
URL_QNN_AAR=https://repo1.maven.org/maven2/com/qualcomm/qti/qnn-runtime/2.51.0/qnn-runtime-2.51.0.aar
URL_QNN_HDRS=https://softwarecenter.qualcomm.com/api/download/software/sdks/Qualcomm_AI_Runtime_Community/All/2.40.0.251030/v2.40.0.251030.zip

print_only=0
positional=()
for arg in "$@"; do
  case "$arg" in
    --print-only) print_only=1 ;;
    -*) echo "error: unknown option $arg" >&2; exit 2 ;;
    *) positional+=("$arg") ;;
  esac
done
[ "${#positional[@]}" -le 1 ] || { echo "usage: build-sherpa-qnn.sh [OUTDIR] [--print-only]" >&2; exit 2; }
positional=("${positional[0]:-$ROOT_DIR/app/npu-captions}")
OUTDIR="$(mkdir -p "${positional[0]}" && cd "${positional[0]}" && pwd)"
[ -z "$(ls -A "$OUTDIR")" ] || { echo "error: $OUTDIR is not empty" >&2; exit 2; }

WORK="${SHERPA_QNN_WORK:-$(mktemp -d "${TMPDIR:-/tmp}/sherpa-qnn-work.XXXXXX")}"
mkdir -p "$WORK/dl" "$WORK/src" "$WORK/out"
WORK="$(cd "$WORK" && pwd -P)"
echo "work folder: $WORK (may be deleted afterwards)"

sha256file() { sha256sum "$1" | awk '{print $1}'; }
fail() { echo "build-sherpa-qnn: error: $*" >&2; exit 1; }

get() { # url dest
  local url="$1" dest="$2"
  if [ ! -s "$dest" ]; then
    curl -fL --retry 3 -o "$dest" "$url" || fail "download failed: $url"
  fi
}

echo "== toolchain"
S="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
[ -d "$S" ] || fail "Android SDK not found at $S (set ANDROID_HOME)"
# The pinned NDK first: ANDROID_NDK_HOME often names another one (GitHub's runners).
NDK="$S/ndk/$PIN_NDK"
[ -d "$NDK" ] || NDK="${ANDROID_NDK_HOME:-}"
[ -n "$NDK" ] && [ -d "$NDK" ] || fail "NDK $PIN_NDK not found; install it: sdkmanager 'ndk;$PIN_NDK' 'cmake;$PIN_CMAKE'"
NDK_REV="$(awk -F'= *' '/^Pkg.Revision/{print $2}' "$NDK/source.properties" 2>/dev/null || true)"
[ "$NDK_REV" = "$PIN_NDK" ] || fail "NDK revision '$NDK_REV' != pinned $PIN_NDK (native2.log); refusing drift; install it: sdkmanager 'ndk;$PIN_NDK'"
LLVM_BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
[ -x "$LLVM_BIN/llvm-strip" ] || fail "llvm-strip not found under $LLVM_BIN"
CMAKE_BIN="$(ls "$S"/cmake/$PIN_CMAKE/bin/cmake 2>/dev/null | head -1)"
[ -n "$CMAKE_BIN" ] || fail "cmake $PIN_CMAKE not found under $S/cmake; install it: sdkmanager 'cmake;$PIN_CMAKE'"
echo "ndk=$NDK_REV cmake=$("$CMAKE_BIN" --version | head -1)"

echo "== sherpa source (pinned commit)"
if [ ! -d "$WORK/src/sherpa-onnx/.git" ]; then
  git clone --depth 1 --branch v2.0.4 "$URL_SHERPA_SRC" "$WORK/src/sherpa-onnx"
fi
head="$(git -C "$WORK/src/sherpa-onnx" rev-parse HEAD)"
[ "$head" = "$PIN_SHERPA_COMMIT" ] || fail "sherpa source HEAD $head != pin $PIN_SHERPA_COMMIT"

echo "== stock sherpa AAR (hash-checked)"
STOCK="$WORK/dl/sherpa-onnx-static-link-onnxruntime-2.0.4.aar"
get "$URL_STOCK_AAR" "$STOCK"
[ "$(sha256file "$STOCK")" = "$PIN_STOCK_AAR" ] || fail "stock AAR sha256 mismatch (pin $PIN_STOCK_AAR)"

echo "== onnxruntime static lib (hash-checked)"
ONNX_ZIP="$WORK/dl/onnxruntime-static.zip"
get "$URL_ONNX_ZIP" "$ONNX_ZIP"
L="$WORK/ort-static"
mkdir -p "$L"
python3 - "$ONNX_ZIP" "$L" <<'PYEOF'
import sys, zipfile
src, out = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(src) as z:
    z.extractall(out)
PYEOF
L="$L/onnxruntime-android-arm64-v8a-static_lib-1.28.2"  # the zip has one top folder
[ -f "$L/lib/libonnxruntime.a" ] || fail "onnxruntime zip lacks lib/libonnxruntime.a"
[ "$(sha256file "$L/lib/libonnxruntime.a")" = "$PIN_ONNX_A" ] || fail "libonnxruntime.a sha256 mismatch (pin $PIN_ONNX_A)"
[ -d "$L/include" ] || fail "onnxruntime zip lacks include/"

echo "== Qualcomm headers (range requests, recipe/hdr.py logic, hash-checked)"
QNN_SDK="$WORK/qnnsdk"
# A filled SHERPA_QNN_WORK (machine without network) is used as it is; the
# hash check below covers both.
[ -d "$QNN_SDK/include/QNN" ] || python3 - "$URL_QNN_HDRS" "$QNN_SDK/include" <<'PYEOF'
import io,sys,zipfile,urllib.request as u,os
U=sys.argv[1]; out=sys.argv[2]
class H(io.RawIOBase):
    def __init__(s):
        r=u.urlopen(u.Request(U,headers={'Range':'bytes=0-0'})); s.n=int(r.headers['Content-Range'].split('/')[1]); s.p=0
    def seekable(s): return True
    def readable(s): return True
    def tell(s): return s.p
    def seek(s,o,w=0): s.p=o if w==0 else s.p+o if w==1 else s.n+o; return s.p
    def readinto(s,b):
        if s.p>=s.n or not len(b): return 0
        e=min(s.n,s.p+len(b))-1; d=u.urlopen(u.Request(U,headers={'Range':f'bytes={s.p}-{e}'})).read(); b[:len(d)]=d; s.p+=len(d); return len(d)
z=zipfile.ZipFile(io.BufferedReader(H(),1<<20)); k=0
for i in z.infolist():
    if '/include/QNN/' in i.filename and not i.is_dir():
        p=os.path.join(out,'QNN',os.path.relpath(i.filename.split('/include/QNN/')[1])); assert '..' not in p
        os.makedirs(os.path.dirname(p),exist_ok=True); open(p,'wb').write(z.read(i)); k+=1
print(k,'headers extracted')
PYEOF
if ! python3 - "$QNN_SDK" "$PIN_HEADERS" <<'PYEOF'
import hashlib, os, sys
root, pinlist = sys.argv[1], sys.argv[2]
bad = missing = 0
want = {}
for line in open(pinlist):
    line = line.strip()
    if not line: continue
    sha, path = line.split(None, 1)
    want[path.strip()] = sha
for path, sha in sorted(want.items()):
    f = os.path.join(root, path)
    if not os.path.isfile(f):
        missing += 1; print("missing header", path); continue
    got = hashlib.sha256(open(f, "rb").read()).hexdigest()
    if got != sha:
        bad += 1; print("hash mismatch", path)
sys.exit(1 if (bad or missing) else 0)
PYEOF
then fail "Qualcomm headers do not match scripts/sherpa-qnn-headers.sha256"; fi
echo "headers verified against the committed list"

echo "== Qualcomm runtime AAR (hash-checked) -> libs/"
QNN_AAR="$WORK/dl/qnn-runtime-2.51.0.aar"
get "$URL_QNN_AAR" "$QNN_AAR"
[ "$(sha256file "$QNN_AAR")" = "$PIN_QNN_AAR" ] || fail "qnn-runtime AAR sha256 mismatch (pin $PIN_QNN_AAR)"
LIBS_OUT="$OUTDIR/libs"
mkdir -p "$LIBS_OUT"
python3 - "$QNN_AAR" "$LIBS_OUT" <<'PYEOF'
import os, sys, zipfile
src, out = sys.argv[1], sys.argv[2]
names = ["libQnnHtp.so", "libQnnSystem.so", "libQnnHtpV79Skel.so", "libQnnHtpV79Stub.so"]
found = {}
with zipfile.ZipFile(src) as z:
    for info in z.infolist():
        base = info.filename.rsplit("/", 1)[-1]
        if base in names and "/arm64-v8a/" in info.filename:
            if base in found: sys.exit(f"duplicate {base} in qnn-runtime AAR")
            found[base] = z.read(info)
missing = [n for n in names if n not in found]
if missing: sys.exit(f"qnn-runtime AAR lacks arm64-v8a {missing}")
with zipfile.ZipFile(src) as z:
    notices = [n for n in z.namelist() if n.rsplit("/", 1)[-1].lower() == "notice.txt"]
    if len(notices) != 1: sys.exit(f"expected one NOTICE.txt in the qnn-runtime AAR, found {notices}")
    open(os.path.join(out, "..", "NOTICE.txt"), "wb").write(z.read(notices[0]))
for base, data in found.items():
    open(os.path.join(out, base), "wb").write(data)
PYEOF
for name in libQnnHtp.so libQnnSystem.so libQnnHtpV79Skel.so libQnnHtpV79Stub.so; do
  got="$(sha256file "$LIBS_OUT/$name")"
  [ "$got" = "${PIN_LIBQNN[$name]}" ] || fail "$name sha256 $got != pin ${PIN_LIBQNN[$name]}"
done
[ "$(sha256file "$OUTDIR/NOTICE.txt")" = "$PIN_QNN_NOTICE" ] || fail "Qualcomm NOTICE.txt sha256 mismatch"
echo "four libQnn staged into $LIBS_OUT (hashes pinned)"

echo "== build the QNN sherpa library (recipe/b.sh cmake, NDK pinned)"
export QNN_SDK_ROOT="$QNN_SDK"
export ANDROID_NDK="$NDK"
export SHERPA_ONNXRUNTIME_LIB_DIR="$L/lib" SHERPA_ONNXRUNTIME_INCLUDE_DIR="$L/include"
B="$WORK/bq"
mkdir "$B" || fail "$B exists: use a new work folder"
# The source files put their own path into the library: map it, so that the
# result does not depend on the folder it was built in. As cmake options: the NDK's
# toolchain file ignores CFLAGS and CXXFLAGS.
MAP="-ffile-prefix-map=$(cd "$WORK" && pwd -P)=/build -ffile-prefix-map=$NDK=/ndk"
( cd "$B" && "$CMAKE_BIN" -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DCMAKE_C_FLAGS="$MAP" -DCMAKE_CXX_FLAGS="$MAP" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF \
    -DSHERPA_ONNX_ENABLE_TTS=OFF -DSHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=OFF -DSHERPA_ONNX_ENABLE_BINARY=OFF -DSHERPA_ONNX_ENABLE_PYTHON=OFF \
    -DSHERPA_ONNX_ENABLE_TESTS=OFF -DSHERPA_ONNX_ENABLE_CHECK=OFF -DSHERPA_ONNX_ENABLE_PORTAUDIO=OFF -DSHERPA_ONNX_ENABLE_WEBSOCKET=OFF \
    -DSHERPA_ONNX_ENABLE_C_API=OFF -DSHERPA_ONNX_ENABLE_JNI=ON -DSHERPA_ONNX_ENABLE_QNN=ON \
    "$WORK/src/sherpa-onnx" > cm.log 2>&1 ) || { tail -40 "$B/cm.log"; fail "cmake configure failed"; }
( cd "$B" && "$CMAKE_BIN" --build . --target sherpa-onnx-jni -j"$(nproc)" > mk.log 2>&1 ) || { grep -m15 -A4 'error' "$B/mk.log" || true; tail -5 "$B/mk.log"; fail "cmake build failed"; }
f="$(find "$B" -name libsherpa-onnx-jni.so | head -1)"
[ -n "$f" ] || fail "build produced no libsherpa-onnx-jni.so"
BUILT="$WORK/out/libsherpa-onnx-jni.so"
"$LLVM_BIN/llvm-strip" -o "$BUILT" "$f"
! LC_ALL=C grep -qaF "$(cd "$WORK" && pwd -P)" "$BUILT" || fail "the library still contains the path of the work folder"
echo "stripped library: $BUILT ($(stat -c%s "$BUILT") bytes)"

echo "== put the stripped library into the stock AAR in place of its arm64 one"
AAR_OUT="$OUTDIR/sherpa-qnn.aar"
python3 - "$STOCK" "$BUILT" "$AAR_OUT" <<'PYEOF'
import os, sys, zipfile
stock, built, out = sys.argv[1], sys.argv[2], sys.argv[3]
FIXED_DATE = (1980, 1, 1, 0, 0, 0)
lib = open(built, "rb").read()
with zipfile.ZipFile(stock) as z:
    entries = [(info, z.read(info)) for info in z.infolist()]
names = [info.filename for info, _ in entries]
dupes = sorted({n for n in names if names.count(n) > 1})
if dupes: sys.exit(f"stock AAR duplicate entries {dupes}")
arm64 = [n for n in names if "/arm64-v8a/" in n and n.rsplit("/", 1)[-1] == "libsherpa-onnx-jni.so"]
if len(arm64) != 1: sys.exit(f"expected exactly one arm64-v8a libsherpa-onnx-jni.so, found {arm64}")
target = arm64[0]
# Only the NPU library stays: the other processors' libraries are CPU engines.
# Stored without compression, so the hash does not depend on the zlib version.
replaced = [(info, lib if info.filename == target else data) for info, data in entries
            if not info.is_dir() and (not info.filename.startswith("jni/") or info.filename == target)]
replaced.sort(key=lambda pair: pair[0].filename)
tmp = out + ".tmp"
with zipfile.ZipFile(tmp, "w") as z:
    for info, data in replaced:
        w = zipfile.ZipInfo(info.filename, date_time=FIXED_DATE)
        w.compress_type = zipfile.ZIP_STORED
        w.create_system = 3
        w.external_attr = 0o644 << 16
        z.writestr(w, data)
os.replace(tmp, out)
print("replaced", target)
PYEOF
echo "AAR written deterministically (sorted entries, fixed dates): $AAR_OUT"

echo "== results"
LIB_SHA="$(sha256file "$BUILT")"
AAR_SHA="$(sha256file "$AAR_OUT")"
echo "libsherpa-onnx-jni.so sha256: $LIB_SHA"
echo "sherpa-qnn.aar sha256:       $AAR_SHA"
for name in libQnnHtp.so libQnnSystem.so libQnnHtpV79Skel.so libQnnHtpV79Stub.so; do
  echo "libs/$name sha256: $(sha256file "$LIBS_OUT/$name")"
done
if [ "$print_only" = 1 ]; then
  echo "print-only: pin comparison skipped"
  exit 0
fi
if [ -n "${SHERPA_QNN_BUILT_LIB_PIN:-}" ] && [ "$LIB_SHA" != "$SHERPA_QNN_BUILT_LIB_PIN" ]; then
  echo "build-sherpa-qnn: FAIL the built library hash differs from the pin" >&2
  echo "  libsherpa-onnx-jni.so sha256 $LIB_SHA != pin $SHERPA_QNN_BUILT_LIB_PIN" >&2
  exit 1
fi
if [ "$AAR_SHA" != "$PIN_SHERPA_QNN_AAR" ]; then
  echo "build-sherpa-qnn: FAIL the built library hash differs from the pin" >&2
  echo "  sherpa-qnn.aar sha256 $AAR_SHA != release pin $PIN_SHERPA_QNN_AAR" >&2
  echo "  libsherpa-onnx-jni.so sha256 $LIB_SHA" >&2
  exit 1
fi
echo "sherpa-qnn.aar matches the release pin $PIN_SHERPA_QNN_AAR"
echo "BUILD_SHERPA_QNN_DONE outdir=$OUTDIR"
