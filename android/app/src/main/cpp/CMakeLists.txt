cmake_minimum_required(VERSION 3.22.1)
project(plezy_native)

option(DOVI_ENABLE_LIBDOVI "Link real libdovi" ON)
set(DOVI_LIBDOVI_PREBUILT_ROOT "" CACHE PATH "Path to prebuilt libdovi")
set(MPV_FFMPEG_ROOT "" CACHE PATH "Path to libmpv's FFmpeg headers and shared libraries")

add_library(dovi_bridge SHARED dovi_bridge.cpp)

if(DOVI_ENABLE_LIBDOVI)
    add_library(dovi_static STATIC IMPORTED)
    set_target_properties(dovi_static PROPERTIES
        IMPORTED_LOCATION "${DOVI_LIBDOVI_PREBUILT_ROOT}/${ANDROID_ABI}/lib/libdovi.a")
    target_compile_definitions(dovi_bridge PRIVATE DOVI_REAL_LINKED=1)
    target_include_directories(dovi_bridge PRIVATE ${CMAKE_SOURCE_DIR}/include)
    target_link_libraries(dovi_bridge dovi_static log)
else()
    target_compile_definitions(dovi_bridge PRIVATE DOVI_REAL_LINKED=0)
    target_link_libraries(dovi_bridge log)
endif()

foreach(ffmpeg_library avcodec avutil swresample)
    add_library(${ffmpeg_library} SHARED IMPORTED)
    set_target_properties(${ffmpeg_library} PROPERTIES
        IMPORTED_LOCATION "${MPV_FFMPEG_ROOT}/native/${ANDROID_ABI}/lib${ffmpeg_library}.so")
endforeach()

add_library(ffmpegJNI SHARED
    media3_ffmpeg_decoder/ffmpeg_jni.cc)
target_compile_features(ffmpegJNI PRIVATE cxx_std_17)
target_include_directories(ffmpegJNI PRIVATE
    "${MPV_FFMPEG_ROOT}/include"
    "${CMAKE_CURRENT_SOURCE_DIR}/media3_ffmpeg_decoder")
target_link_libraries(ffmpegJNI
    avcodec
    avutil
    swresample
    android
    log)

# Offscreen FEL experiment, independent of the installed Shining renderer.
add_library(fel_gpu_probe SHARED fel_gpu_probe.cpp)
target_compile_features(fel_gpu_probe PRIVATE cxx_std_17)
target_include_directories(fel_gpu_probe PRIVATE "${MPV_FFMPEG_ROOT}/include")
target_link_libraries(fel_gpu_probe avcodec avutil android EGL GLESv3 dl log)

# COM-Lite reconstruction core. Shader embedded verbatim at configure time.
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
    "${CMAKE_CURRENT_SOURCE_DIR}/com_lite_reconstruct.glsl")
file(READ "${CMAKE_CURRENT_SOURCE_DIR}/com_lite_reconstruct.glsl" COM_LITE_GLSL)
configure_file(com_lite_shader.h.in "${CMAKE_CURRENT_BINARY_DIR}/com_lite_shader.h" @ONLY)
target_sources(fel_gpu_probe PRIVATE com_lite_gpu.cpp)
target_include_directories(fel_gpu_probe PRIVATE "${CMAKE_CURRENT_BINARY_DIR}")

# Native Tegra FEL experiment; never attached to a display surface.
if(ANDROID_ABI STREQUAL "arm64-v8a")
  target_sources(fel_gpu_probe PRIVATE tegra_fel.cpp)
  set_source_files_properties(tegra_fel.cpp PROPERTIES COMPILE_OPTIONS "-O3")
endif()
