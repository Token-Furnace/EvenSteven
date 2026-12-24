# G.729 plugin for the prebuilt Linphone SDK. Run it through
# scripts/build-libmsbcg729.sh, which checks the pins of every input.
#
#   BCG729_SRC   bcg729 release tree (its own CMake project, unmodified)
#   SDK_SRC      linphone-sdk source tree: headers and mediastreamer2's g729.c
#   SDK_LIBS     jni/<abi> folder of the matching Linphone SDK AAR
cmake_minimum_required(VERSION 3.22)
project(msbcg729 C)

foreach(v BCG729_SRC SDK_SRC SDK_LIBS)
  if(NOT DEFINED ${v})
    message(FATAL_ERROR "${v} is required")
  endif()
endforeach()

# Static, position independent: the codec lives inside the plugin.
set(BUILD_SHARED_LIBS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
add_subdirectory(${BCG729_SRC} bcg729 EXCLUDE_FROM_ALL)

add_library(msbcg729 SHARED
  plugin.c
  ${SDK_SRC}/mediastreamer2/src/audiofilters/g729.c)
target_include_directories(msbcg729 PRIVATE
  ${SDK_SRC}/mediastreamer2/include
  ${SDK_SRC}/ortp/include
  ${SDK_SRC}/bctoolbox/include
  ${BCG729_SRC}/include)
target_compile_options(msbcg729 PRIVATE -fvisibility=hidden)
target_link_libraries(msbcg729 PRIVATE
  bcg729
  ${SDK_LIBS}/libmediastreamer2.so
  ${SDK_LIBS}/libortp.so
  ${SDK_LIBS}/libbctoolbox.so)
target_link_options(msbcg729 PRIVATE
  -Wl,-z,max-page-size=16384
  -Wl,-z,common-page-size=16384
  -Wl,--exclude-libs,ALL
  -Wl,--no-undefined)
