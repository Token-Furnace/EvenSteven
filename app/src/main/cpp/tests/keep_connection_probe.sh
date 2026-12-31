#!/bin/sh
# #1712: off-phone test of keep_connection.c. Needs an x86_64 emulator, no app, no account.
#   keep_connection_probe.sh build OUT           on a builder (needs ANDROID_NDK_HOME, cmake, openssl)
#   keep_connection_probe.sh run OUT             ADB="es-ship emu adb ID" (default: adb)
# The app must be installed on the emulator: the test uses the SDK libraries of that build.
# "without" must show the fault with the stock SDK, "with" must keep the connection.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
out=$2
case $1 in
build)
    mkdir -p "$out"
    cmake -S "$here/.." -B "$out-cmake" -DANDROID_ABI=x86_64 -DANDROID_PLATFORM=android-30 -DANDROID_STL=none \
        -DCMAKE_SHARED_LINKER_FLAGS=-s -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" -DCMAKE_BUILD_TYPE=Release
    cmake --build "$out-cmake"
    cp "$out-cmake/libevensteven_codecs.so" "$out/"
    "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/clang --target=x86_64-linux-android30 -rdynamic -Wall -Wextra -Werror \
        -o "$out/probe" "$here/keep_connection_probe.c" -ldl
    openssl req -x509 -newkey rsa:2048 -nodes -days 3650 -subj /CN=lab.example -addext subjectAltName=DNS:lab.example \
        -keyout "$out/key.pem" -out "$out/cert.pem" 2>/dev/null
    ;;
run)
    adb=${ADB:-adb}
    dir=/data/local/tmp/es1712 # at most 22 characters, see the probe
    $adb shell "mkdir -p $dir"
    # In the command itself: push and stdin do not work through es-ship.
    for f in probe libevensteven_codecs.so cert.pem key.pem; do
        $adb shell "echo $(gzip -c "$out/$f" | base64 -w0) | base64 -d | gzip -d >$dir/$f"
    done
    apk=$($adb shell pm path org.evensteven.phone | head -1 | tr -d '\r')
    apk=${apk#package:}
    libs=${apk%/*}/lib/x86_64
    $adb shell "cd $dir && unzip -oqj $apk 'assets/org.linphone.core/share/belr/grammars/*'"
    result=0
    for mode in without with; do
        $adb shell "cd $dir && chmod 755 probe && LD_LIBRARY_PATH=$dir:$libs timeout 60 ./probe $mode $dir" >"$out/$mode.log" 2>&1 || true
        grep -E '^(client|server|RESULT)|DNS resolution returned|ertificate verif|Cannot connect' "$out/$mode.log" || true
        tail -1 "$out/$mode.log"
        grep -q '^PASS' "$out/$mode.log" || result=1
    done
    exit $result
    ;;
esac
