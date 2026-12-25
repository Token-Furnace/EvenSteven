#!/usr/bin/env bash
# Reproducible build of the pinned libbaresip JNI shim (issue #44,
# build s1-baresip44-001): OpenSSL + libre + baresip (static, audio
# minimum modules) + engine-baresip/src/main/cpp/jni_baresip_shim.c,
# linked into one libbaresip.so per ABI with 16 KiB page alignment.
#
# Pins (verified 2026-12-18, packet §3):
#   baresip  v4.14.0   96a5de241db5f6a57fab30e8b73f9f54bdf9be53  BSD-3-Clause
#   libre    v4.14.0   7e18b65d09696a1b0418888d82be2e44e2917af6  BSD-3-Clause
#   OpenSSL  3.5.0     636dfadc70ce26f2473870570bfd9ec352806b1d  Apache-2.0
#   NDK      r30       30.0.16248370 (candidate-to-verify pin; any r27+ works,
#                      revision recorded in the output manifest)
#
# Required environment:
#   ANDROID_NDK_HOME   NDK r27+ home (source.properties Pkg.Revision >= 27)
# Optional:
#   BARESIP_BUILD_DIR  work area (default: $HOME/development/tmp/sipcore44)
#   ABIS               space-separated (default: "arm64-v8a armeabi-v7a")
#
# Outputs: engine-baresip/src/main/jniLibs/<abi>/libbaresip.so (gitignored;
# the consumer-side staging that packaged it is removed with its switch
# (#1299): no build bundles it, lab/manual runs only) + per-ABI sha256/symbol
# manifest on stdout.
#
# Documented local source patches applied to the pinned trees (idempotent):
#   1. baresip cmake/modules.cmake rewritten to the audio-minimum module
#      list (account g711 g722 srtp dtls_srtp aaudio auconv auresamp plc).
#   2. modules/aaudio: AAudio session/usage/input-preset APIs (Android 28+)
#      no-opped below API 28 so the library loads on older devices (inert at
#      the current minSdk 33 floor; the shim is kept for the pinned tree).
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SHIM_SRC="$ROOT_DIR/engine-baresip/src/main/cpp/jni_baresip_shim.c"
JNI_OUT_ROOT="$ROOT_DIR/engine-baresip/src/main/jniLibs"
WORK="${BARESIP_BUILD_DIR:-$HOME/development/tmp/sipcore44}"
ABIS="${ABIS:-arm64-v8a armeabi-v7a}"

# The v7 builder goldens have no host make/cmake of their own: the NDK ships
# a host make and the Android SDK ships cmake/ninja. Prefer them when the
# plain names are missing (a normal workstation is unaffected).
if [ -n "${ANDROID_NDK_HOME:-}" ] &&
   [ -x "$ANDROID_NDK_HOME/prebuilt/linux-x86_64/bin/make" ] &&
   ! command -v make >/dev/null 2>&1; then
  PATH="$ANDROID_NDK_HOME/prebuilt/linux-x86_64/bin:$PATH"
fi
if [ -n "${ANDROID_HOME:-}" ] && ! command -v cmake >/dev/null 2>&1; then
  sdk_cmake_bin="$(ls -d "$ANDROID_HOME"/cmake/*/bin 2>/dev/null | head -1 || true)"
  if [ -n "$sdk_cmake_bin" ]; then
    PATH="$sdk_cmake_bin:$PATH"
  fi
fi
export PATH

NDK="${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to an NDK r27+ home}"
NDK_REVISION="$(awk -F'= *' '/^Pkg.Revision/{print $2}' "$NDK/source.properties")"
NDK_MAJOR="${NDK_REVISION%%.*}"
if [ -z "${NDK_MAJOR}" ] || [ "${NDK_MAJOR}" -lt 27 ]; then
  echo "error: ANDROID_NDK_HOME must be NDK r27+ (found '${NDK_REVISION:-unknown}')" >&2
  exit 1
fi
LLVM_BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
[ -x "$LLVM_BIN/clang" ] || { echo "error: NDK clang not found under $LLVM_BIN" >&2; exit 1; }

PIN_BARESIP=96a5de241db5f6a57fab30e8b73f9f54bdf9be53
PIN_RE=7e18b65d09696a1b0418888d82be2e44e2917af6
PIN_OPENSSL=636dfadc70ce26f2473870570bfd9ec352806b1d

clone_pinned() { # url dir tag pin
  local url="$1" dir="$2" tag="$3" pin="$4"
  if [ ! -d "$dir/.git" ]; then
    git clone --depth 1 --branch "$tag" "$url" "$dir"
  fi
  local head
  head="$(git -C "$dir" rev-parse HEAD)"
  if [ "$head" != "$pin" ]; then
    echo "error: $dir HEAD $head != pin $pin (refusing drift)" >&2
    exit 1
  fi
}

mkdir -p "$WORK/src" "$WORK/out" "$WORK/build"
clone_pinned https://github.com/baresip/baresip.git "$WORK/src/baresip" v4.14.0 "$PIN_BARESIP"
clone_pinned https://github.com/baresip/re.git "$WORK/src/re" v4.14.0 "$PIN_RE"
clone_pinned https://github.com/openssl/openssl.git "$WORK/src/openssl" openssl-3.5.0 "$PIN_OPENSSL"

page_flags="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"

build_openssl() { # abi openssl-target
  local abi="$1" target="$2"
  local out="$WORK/out/$abi/openssl"
  if [ -f "$out/lib/libcrypto.a" ]; then
    echo "openssl $abi: cached"
    return 0
  fi
  (
    export ANDROID_NDK_ROOT="$NDK"
    export PATH="$LLVM_BIN:$PATH"
    cd "$WORK/src/openssl"
    make distclean >/dev/null 2>&1 || true
    ./Configure "$target" -D__ANDROID_API__=33 --prefix="$out" --openssldir="$out/ssl" \
      no-shared no-tests no-ui no-engine no-async no-dso no-comp no-zlib >"$WORK/openssl-$abi-configure.log" 2>&1
    make -j"$(nproc)" build_sw >"$WORK/openssl-$abi-build.log" 2>&1
    make install_sw >"$WORK/openssl-$abi-install.log" 2>&1
  )
  echo "openssl $abi: built"
}

build_re_baresip() { # abi triple
  local abi="$1" triple="$2"
  local ssl_out="$WORK/out/$abi/openssl"
  local common=(
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake"
    -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-33
    -DCMAKE_BUILD_TYPE=Release
    -DCMAKE_C_FLAGS="$page_flags"
    -DCMAKE_CXX_FLAGS="$page_flags"
    -DCMAKE_EXE_LINKER_FLAGS="$page_flags"
    -DCMAKE_SHARED_LINKER_FLAGS="$page_flags"
  )
  # libre (static only)
  local re_build="$WORK/build/$abi/re" re_out="$WORK/out/$abi/re"
  rm -rf "$re_build"; mkdir -p "$re_build"
  cmake -S "$WORK/src/re" -B "$re_build" "${common[@]}" \
    -DLIBRE_BUILD_SHARED=OFF -DLIBRE_BUILD_STATIC=ON -DBUILD_TESTING=OFF \
    -DOPENSSL_ROOT_DIR="$ssl_out" \
    -DOPENSSL_INCLUDE_DIR="$ssl_out/include" \
    -DOPENSSL_CRYPTO_LIBRARY="$ssl_out/lib/libcrypto.a" \
    -DOPENSSL_SSL_LIBRARY="$ssl_out/lib/libssl.a" \
    -DCMAKE_INSTALL_PREFIX="$re_out" >"$re_build-config.log" 2>&1
  cmake --build "$re_build" -j"$(nproc)" >"$re_build-build.log" 2>&1
  cmake --install "$re_build" >"$re_build-install.log" 2>&1

  # Documented local patches (idempotent).
  python3 - "$WORK/src/baresip/cmake/modules.cmake" <<'PYEOF'
import re, sys
path = sys.argv[1]
text = open(path).read()
want = ["account", "g711", "g722", "srtp", "dtls_srtp", "aaudio", "auconv", "auresamp", "plc"]
new_block = "set(MODULES\n" + "".join(f"  {m}\n" for m in want) + ")\n"
updated, n = re.subn(r"set\(MODULES\n.*?\)\n", new_block, text, count=1, flags=re.S)
assert n == 1, "MODULES block not found"
open(path, "w").write(updated)
PYEOF
  python3 - "$WORK/src/baresip/modules/aaudio" <<'PYEOF'
import sys, pathlib
block = """
/* EvenSteven build patch (s1-baresip44-001): AAudio session/usage/input-preset
 * APIs require Android 28. No-op below 28 (inert at minSdk 33). */
#if defined(__ANDROID_API__) && __ANDROID_API__ < 28
#define AAudioStreamBuilder_setSessionId(b, s) ((void)0)
#define AAudioStreamBuilder_setUsage(b, u) ((void)0)
#define AAudioStreamBuilder_setInputPreset(b, p) ((void)0)
#define AAudioStream_getSessionId(st) (0)
#define AAudioStream_getUsage(st) (0)
#define AAudioStream_getInputPreset(st) (0)
#endif
"""
mod = pathlib.Path(sys.argv[1])
for name in ("player.c", "recorder.c"):
    p = mod / name
    text = p.read_text()
    if "EvenSteven build patch (s1-baresip44-001)" in text:
        continue
    anchor = '#include "aaudio.h"'
    assert anchor in text, f"anchor missing in {p}"
    p.write_text(text.replace(anchor, anchor + "\n" + block, 1))
PYEOF

  # baresip (static; modules merged into libbaresip.a)
  local bare_build="$WORK/build/$abi/baresip"
  rm -rf "$bare_build"; mkdir -p "$bare_build"
  cmake -S "$WORK/src/baresip" -B "$bare_build" "${common[@]}" \
    -DCMAKE_C_FLAGS="$page_flags -I$re_out/include -I$re_out/include/re" \
    -DSTATIC=ON -DBUILD_TESTING=OFF \
    -DCMAKE_PREFIX_PATH="$re_out" -Dre_DIR="$re_out/lib/cmake/re" \
    -DRE_INCLUDE_DIR="$re_out/include" -DRE_LIBRARY="$re_out/lib/libre.a" \
    -DOPENSSL_ROOT_DIR="$ssl_out" \
    -DOPENSSL_INCLUDE_DIR="$ssl_out/include" \
    -DOPENSSL_CRYPTO_LIBRARY="$ssl_out/lib/libcrypto.a" \
    -DOPENSSL_SSL_LIBRARY="$ssl_out/lib/libssl.a" \
    -DCMAKE_INSTALL_PREFIX="$WORK/out/$abi/baresip" >"$bare_build-config.log" 2>&1
  # Library target only: the upstream selftest target is not needed for the
  # shim and is fragile on some ABIs (armeabi test/sip/user.c).
  cmake --build "$bare_build" -j"$(nproc)" --target baresip >"$bare_build-build.log" 2>&1
  echo "baresip $abi: built"
}

build_shim() { # abi triple
  local abi="$1" triple="$2"
  local ssl_out="$WORK/out/$abi/openssl" re_out="$WORK/out/$abi/re"
  local bare_a="$WORK/build/$abi/baresip/libbaresip.a"
  local clang="$LLVM_BIN/${triple}-clang"
  [ -x "$clang" ] || clang="$LLVM_BIN/clang"
  local out_dir="$JNI_OUT_ROOT/$abi"
  mkdir -p "$out_dir"
  local shim_obj="$WORK/build/$abi/jni_baresip_shim.o"
  "$clang" -O2 -fPIC \
    -I"$NDK/sysroot/usr/include" \
    -I"$re_out/include" -I"$re_out/include/re" \
    -I"$WORK/src/baresip/include" -I"$ssl_out/include" \
    -c "$SHIM_SRC" -o "$shim_obj"
  "$clang" -shared -o "$out_dir/libbaresip.so" "$shim_obj" \
    -Wl,--whole-archive "$bare_a" "$re_out/lib/libre.a" -Wl,--no-whole-archive \
    "$ssl_out/lib/libssl.a" "$ssl_out/lib/libcrypto.a" \
    -laaudio -latomic -ldl -lm -llog -lz \
    -Wl,-soname,libbaresip.so $page_flags
  echo "shim $abi: $out_dir/libbaresip.so"
  sha256sum "$out_dir/libbaresip.so"
  "$LLVM_BIN/llvm-nm" -D --defined-only "$out_dir/libbaresip.so" | grep ' T Java_org_evensteven' || true
  "$LLVM_BIN/llvm-readelf" -lW "$out_dir/libbaresip.so" | grep -E 'LOAD' | head -4
}

# Host-side classifier test (issue #44 HOLD(c)): configured vs negotiated
# must stay distinguishable. Compiled with the host C compiler; a failure
# here fails the whole build before any ABI work.
#
# The v7 builder goldens have the NDK but no host C compiler, so the host
# tests are skipped loudly there instead of failing the payload build; they
# still gate every machine that has cc.
if command -v cc >/dev/null 2>&1; then
  echo "== menc classifier host test"
  cc -Wall -Wextra -o "$WORK/test_menc_classify" \
    "$ROOT_DIR/engine-baresip/src/test/cpp/test_menc_classify.c"
  "$WORK/test_menc_classify"

  # Account and outbound address strings: the transport must reach libre as a
  # URI parameter, else a TLS line registers over UDP.
  echo "== account uri host test"
  cc -Wall -Wextra -o "$WORK/test_account_uri" \
    "$ROOT_DIR/engine-baresip/src/test/cpp/test_account_uri.c"
  "$WORK/test_account_uri"

  # Host-side PCM tap ring test (#834 G1): the SPSC staging ring between the
  # baresip audio threads and the JNI drain thread. Same rule: a failure
  # fails the whole build before any ABI work. Hard timeout: a racing ring
  # hang must fail the build, never spin forever.
  echo "== pcm tap ring host test"
  cc -Wall -Wextra -pthread -o "$WORK/test_pcm_tap_ring" \
    "$ROOT_DIR/engine-baresip/src/test/cpp/test_pcm_tap_ring.c"
  if command -v timeout >/dev/null 2>&1; then
    timeout 120 "$WORK/test_pcm_tap_ring"
  else
    "$WORK/test_pcm_tap_ring"
  fi

  # Host-side event-loop test: stopping an idle loop must neither hang nor
  # block the caller. Compiled with the event-loop part of the pinned libre
  # itself (epoll, as on Android), because the defect was in how re_cancel()
  # treats an idle loop. The rest of libre needs a host TLS library.
  echo "== engine loop host test"
  re_src="$WORK/src/re/src"
  mkdir -p "$WORK/build/host-re"
  (
    cd "$WORK/build/host-re"
    cc -c -O1 -w -D_GNU_SOURCE -DLINUX -DHAVE_EPOLL -DHAVE_PTHREAD -DHAVE_ATOMIC \
      -DHAVE_UNISTD_H -DHAVE_SELECT -DHAVE_INET6 -DRELEASE \
      -DOS='"host"' -DARCH='"host"' -DVERSION='"host"' -I"$WORK/src/re/include" \
      "$re_src"/main/{init,main,method}.c "$re_src"/thread/{posix,thread}.c \
      "$re_src"/{async,dbg,fmt,hash,list,mbuf,mem,mqueue,net,sa,sys,tmr}/*.c
    ar rcs libre-loop.a ./*.o
  )
  cc -Wall -Wextra -pthread -D_GNU_SOURCE -DHAVE_ATOMIC -DHAVE_PTHREAD -I"$WORK/src/re/include" \
    -o "$WORK/test_engine_loop" \
    "$ROOT_DIR/engine-baresip/src/test/cpp/test_engine_loop.c" \
    "$WORK/build/host-re/libre-loop.a" -lm
  "$WORK/test_engine_loop"
else
  echo "== host tests SKIPPED: no host C compiler (cc) on this machine"
fi

for abi in $ABIS; do
  case "$abi" in
    arm64-v8a)   triple=aarch64-linux-android33;      ssl_target=android-arm64 ;;
    armeabi-v7a) triple=armv7a-linux-androideabi33;   ssl_target=android-arm ;;
    x86_64)      triple=x86_64-linux-android33;       ssl_target=android-x86_64 ;;
    *) echo "error: unknown ABI $abi" >&2; exit 2 ;;
  esac
  build_openssl "$abi" "$ssl_target"
  build_re_baresip "$abi" "$triple"
  build_shim "$abi" "$triple"
done

echo "BARESIP_BUILD_DONE ndk=$NDK_REVISION abis=$ABIS"
echo "Pin manifest: baresip=$PIN_BARESIP re=$PIN_RE openssl=$PIN_OPENSSL ndk=$NDK_REVISION"
