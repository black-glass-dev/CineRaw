# CineRaw native core — C++23, -O3, NEON where it matters.
cmake_minimum_required(VERSION 3.22.1)
project(cineraw LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# ---------------------------------------------------------------------------
# libjpeg-turbo: the saved JPEG is encoded here (4:4:4, quality 100).
# Fetched at a pinned release and built static, without tools or the Java/TurboJPEG
# APIs. SIMD is used on ARM (NEON). x86 needs NASM for SIMD, so it stays off there;
# that path is only the emulator.
# ---------------------------------------------------------------------------
include(FetchContent)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(ENABLE_SHARED OFF CACHE BOOL "" FORCE)
set(ENABLE_STATIC ON CACHE BOOL "" FORCE)
set(WITH_TURBOJPEG OFF CACHE BOOL "" FORCE)
set(WITH_TOOLS OFF CACHE BOOL "" FORCE)
set(WITH_TESTS OFF CACHE BOOL "" FORCE)
if(ANDROID_ABI MATCHES "x86")
    set(WITH_SIMD OFF CACHE BOOL "" FORCE)
else()
    set(WITH_SIMD ON CACHE BOOL "" FORCE)
endif()
FetchContent_Declare(libjpeg_turbo
    URL https://github.com/libjpeg-turbo/libjpeg-turbo/archive/refs/tags/3.2.2.tar.gz
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE
)
FetchContent_MakeAvailable(libjpeg_turbo)

add_library(cineraw SHARED
    jni_bridge.cpp
    core/histogram.cpp
    core/focus_peaking.cpp
    core/zebra.cpp
    core/wb_kelvin.cpp
    core/raw_thumbnail.cpp
    core/raw_develop.cpp
    core/jpeg_encode.cpp
)

target_include_directories(cineraw PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/core
    ${libjpeg_turbo_SOURCE_DIR}
    ${libjpeg_turbo_BINARY_DIR}
)

target_compile_options(cineraw PRIVATE
    -O3
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -ffunction-sections
    -fdata-sections
    -Wall
    -Wextra
    -Wno-unused-parameter
)

target_link_options(cineraw PRIVATE
    -Wl,--gc-sections
)

find_library(log-lib log)
find_library(jnigraphics-lib jnigraphics)

if(TARGET jpeg-static)
    set(CINERAW_JPEG_LIB jpeg-static)
else()
    set(CINERAW_JPEG_LIB jpeg)
endif()

target_link_libraries(cineraw PRIVATE
    ${log-lib}
    ${jnigraphics-lib}
    ${CINERAW_JPEG_LIB}
)
