# EvenSteven #834 - Linphone PCM tap native library (engineFull only).
#
# Built by Gradle only when -PlinphoneTapNative is set and the engine is not
# engine-free (see app/build.gradle.kts). Default and engine-free builds do not
# configure this project at all.
#
# The library has no link-time dependency on the Linphone SDK libraries: all
# SDK entry points are resolved with dlopen/dlsym at runtime (tap_jni.c), so
# load order is controlled by the Kotlin bridge and an engine-free process can
# never pull Linphone in through this .so.

cmake_minimum_required(VERSION 3.22.1)

project(evensteven_tap C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

add_library(evensteven_tap SHARED
    evensteven_tap.c
    tap_jni.c
    video_feedback.c)

# The PCM staging ring is shared with the baresip shim: one header, one host
# test, two native trees (engine-baresip/src/main/cpp/pcm_tap_ring.h).
target_include_directories(evensteven_tap PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../engine-baresip/src/main/cpp)

target_compile_options(evensteven_tap PRIVATE
    -Wall
    -Wextra
    -Werror
    -fvisibility=hidden
    $<$<CONFIG:Debug>:-O2>)

# 16 KiB ELF page size for the 64-bit ABIs (Android 15+ devices with 16 KiB
# pages reject 4 KiB-aligned libraries). armeabi-v7a is 32-bit and ungraded.
# Same flags as scripts/build-baresip.sh and scripts/build-tailscale-bridge.sh;
# the final APK gate (scripts/verify-16k-apk.py) grades the packaged .so.
if(ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "x86_64")
    target_link_options(evensteven_tap PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,-z,common-page-size=16384)
endif()

# Pure C, no STL (the Linphone AAR already ships libc++_shared.so; the Gradle
# build passes -DANDROID_STL=none so AGP does not add a second copy).
target_link_libraries(evensteven_tap PRIVATE log)
