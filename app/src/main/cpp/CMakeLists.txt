# JNI wrapper around whisper.cpp (MIT, https://github.com/ggml-org/whisper.cpp), source fetched and
# checksum-verified by the Gradle task fetchWhisperCpp (not committed). CPU only, no OpenMP.
cmake_minimum_required(VERSION 3.22)
project(whisper_jni CXX C)
set(CMAKE_CXX_STANDARD 17)

if(NOT WHISPER_SRC)
  message(FATAL_ERROR "pass -DWHISPER_SRC=<whisper.cpp source dir> (Gradle does)")
endif()

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
add_subdirectory(${WHISPER_SRC} whisper EXCLUDE_FROM_ALL)

add_library(whisper_jni SHARED whisper_jni.cpp)
target_link_libraries(whisper_jni whisper log)
target_compile_options(whisper_jni PRIVATE -O2 -ffunction-sections -fdata-sections)
# Android 15+ 16 KiB pages (repo gate scripts/check-16k-native-inputs.py)
target_link_options(whisper_jni PRIVATE -Wl,-z,max-page-size=16384 -Wl,--gc-sections)
