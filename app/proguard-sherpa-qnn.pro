# Issue #834 release wiring: keep rules that apply only when needed - this file
# is added to the release build only for -PnpuCaptions builds (no sherpa classes
# exist in any other build, so the rules would keep nothing there).
#
# libsherpa-onnx-jni.so registers com.k2fsa.sherpa.onnx.* classes and methods
# by name from native code (JNI_OnLoad FindClass/RegisterNatives) and the AAR
# ships no rules of its own; without these keeps the minified release build
# loses live captions while debug builds keep working.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**
# The :npu Messenger service: declared in the merged manifest only for
# -PnpuCaptions builds and reached through Messenger(handler) + the binder.
-keep class org.evensteven.phone.service.npu.NpuCaptionsService { *; }
# EnumMap<PcmTapDirection, ...>(PcmTapDirection::class.java) resolves the
# enum constants reflectively; keep them in the minified release build.
-keep enum org.evensteven.phone.sip.PcmTapDirection { *; }
