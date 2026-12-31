# EvenSteven #834 - native helpers of the Linphone engine (engineFull only).
#
# evensteven_codecs keeps video off the CPU and is in every build that has the
# engine. evensteven_tap (PCM tap) gives the live captions the call audio: it is
# in every such build except F-Droid, which has no captions (EVENSTEVEN_TAP). Engine-free builds do not configure this project at all
# (see app/build.gradle.kts).
#
# The tap has no link-time dependency on the Linphone SDK libraries: all
# SDK entry points are resolved with dlopen/dlsym at runtime (tap_jni.c), so
# load order is controlled by the Kotlin bridge and an engine-free process can
# never pull Linphone in through this .so.
#
# #819: video_feedback.c is now in evensteven_codecs (always built when engine is present).
# The video key-frame feedback JNI exports live in codecs, not tap. See LinphoneTapNative.kt.

cmake_minimum_required(VERSION 3.22.1)

project(evensteven_native C)

option(EVENSTEVEN_TAP "Build the PCM tap" OFF)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

if(EVENSTEVEN_TAP)
add_library(evensteven_tap SHARED
    evensteven_tap.c
    tap_jni.c)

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
endif()

# #819: video_feedback.c is now in evensteven_codecs (always built when engine is present).
# The video key-frame feedback JNI exports live in codecs, not tap. See LinphoneTapNative.kt.

# #834: opens Linphone's video codecs by name, hardware only (codec_guard.c).
# It must be the root of the lookup group that contains libmediastreamer2.so,
# so it needs a DT_NEEDED entry for it. The real library comes from the AAR and
# is not visible here: link against an empty stand-in with the same soname.
# The stand-in file never carries the real library's name: AGP copies every
# CMake-linked .so (file-api link role=libraries) into its native-libs staging
# folder, where the app module's copy wins over the AAR's, so a stand-in named
# libmediastreamer2.so silently replaced the real library in the APK (#1091).
# libmediastreamer2_linkstub.so links exactly the same way (DT_NEEDED comes
# from -Wl,-soname,libmediastreamer2.so, never from the file name) and is
# excluded from packaging by name in app/build.gradle.kts, so the stub can
# never be loaded or shipped; only the link needs it.
set(MS2_STANDIN ${CMAKE_CURRENT_BINARY_DIR}/standin/libmediastreamer2_linkstub.so)
file(WRITE ${CMAKE_CURRENT_BINARY_DIR}/standin/empty.c "")
add_custom_command(OUTPUT ${MS2_STANDIN}
    COMMAND ${CMAKE_C_COMPILER} --target=${CMAKE_C_COMPILER_TARGET} --sysroot=${CMAKE_SYSROOT}
        -shared -nostdlib -Wl,-soname,libmediastreamer2.so
        -o ${MS2_STANDIN} ${CMAKE_CURRENT_BINARY_DIR}/standin/empty.c
    VERBATIM)
# #1712: the same for liblinphone.so, whose belle_sip_channel_check_dns_reusability
# is replaced in keep_connection.c.
set(LINPHONE_STANDIN ${CMAKE_CURRENT_BINARY_DIR}/standin/liblinphone_linkstub.so)
add_custom_command(OUTPUT ${LINPHONE_STANDIN}
    COMMAND ${CMAKE_C_COMPILER} --target=${CMAKE_C_COMPILER_TARGET} --sysroot=${CMAKE_SYSROOT}
        -shared -nostdlib -Wl,-soname,liblinphone.so
        -o ${LINPHONE_STANDIN} ${CMAKE_CURRENT_BINARY_DIR}/standin/empty.c
    VERBATIM)
add_custom_target(ms2_standin DEPENDS ${MS2_STANDIN} ${LINPHONE_STANDIN})
# AGP hard-links every runtimeFile into CMAKE_LIBRARY_OUTPUT_DIRECTORY (its
# obj/<abi> staging folder) after the build; a workspace that built the old
# stand-in name keeps a stale libmediastreamer2.so there, which would win the
# merge again on a cached rebuild. Drop both names before packaging sees them.
# Only under AGP (CMAKE_LIBRARY_OUTPUT_DIRECTORY set); host builds never stage.
if(CMAKE_LIBRARY_OUTPUT_DIRECTORY)
    add_custom_command(TARGET ms2_standin POST_BUILD
        COMMAND ${CMAKE_COMMAND} -E rm -f
            ${CMAKE_LIBRARY_OUTPUT_DIRECTORY}/libmediastreamer2.so
            ${CMAKE_LIBRARY_OUTPUT_DIRECTORY}/libmediastreamer2_linkstub.so
            ${CMAKE_LIBRARY_OUTPUT_DIRECTORY}/liblinphone_linkstub.so
        VERBATIM)
endif()

add_library(evensteven_codecs SHARED codec_guard.c keep_connection.c video_feedback.c)
add_dependencies(evensteven_codecs ms2_standin)
target_compile_options(evensteven_codecs PRIVATE -Wall -Wextra -Werror -fvisibility=hidden)
if(ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "x86_64")
    target_link_options(evensteven_codecs PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,-z,common-page-size=16384)
endif()
# #819: video_feedback.c includes tap_internal.h which needs pcm_tap_ring.h from engine-baresip.
# The video key-frame feedback JNI exports live in codecs, not tap. See LinphoneTapNative.kt.
target_include_directories(evensteven_codecs PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../engine-baresip/src/main/cpp)
target_link_libraries(evensteven_codecs PRIVATE
    -Wl,--no-as-needed ${MS2_STANDIN} ${LINPHONE_STANDIN} -Wl,--as-needed log dl)
