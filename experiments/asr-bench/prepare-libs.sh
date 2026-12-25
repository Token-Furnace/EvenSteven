#!/bin/bash
# Fetches the public libraries the bench needs into app/libs and app/src/main/jniLibs.
# usage: prepare-libs.sh [download-cache]
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd); d=${1:-$here/.dl}; mkdir -p "$d" "$here/app/libs"
J=$here/app/src/main/jniLibs/arm64-v8a; mkdir -p "$J"; mvn=https://repo1.maven.org/maven2
get() { [ -s "$d/$1" ] || curl -sSfL --retry 3 -o "$d/$1" "$2"; }
get sherpa-static.aar https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar
get ort-qnn.aar $mvn/com/microsoft/onnxruntime/onnxruntime-android-qnn/1.29.0/onnxruntime-android-qnn-1.29.0.aar
# The Whisper programs were compiled with QAIRT 2.51; an older runtime cannot load them.
get qnn-runtime-2.51.aar $mvn/com/qualcomm/qti/qnn-runtime/2.51.0/qnn-runtime-2.51.0.aar
cp "$d/sherpa-static.aar" "$here/app/libs/sherpa-static.aar"
unzip -qop "$d/ort-qnn.aar" classes.jar > "$here/app/libs/ort-qnn-classes.jar"
for l in libQnnHtp libQnnSystem libQnnHtpV79Skel libQnnHtpV79Stub; do unzip -qop "$d/qnn-runtime-2.51.aar" "jni/arm64-v8a/$l.so" > "$J/$l.so"; done
# Moonshine brings its own, older libonnxruntime.so. Give the QNN one a different name of the same length.
unzip -qop "$d/ort-qnn.aar" jni/arm64-v8a/libonnxruntime.so | sed 's/libonnxruntime\.so/libonnxruntimq.so/g' > "$J/libonnxruntimq.so"
unzip -qop "$d/ort-qnn.aar" jni/arm64-v8a/libonnxruntime4j_jni.so | sed 's/libonnxruntime\.so/libonnxruntimq.so/g' > "$J/libonnxruntime4j_jni.so"
for f in libonnxruntimq libonnxruntime4j_jni; do readelf -d "$J/$f.so" | grep -E 'SONAME|onnxruntim'; done
