# CineRaw native core — C++23, -O3, NEON where it matters.
cmake_minimum_required(VERSION 3.22.1)
project(cineraw LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# ---------------------------------------------------------------------------
# libjpeg-turbo: the saved JPEG is encoded here (4:4:4, quality 100).
# libjpeg-turbo refuses add_subdirectory() (its CMakeLists stops with a FATAL_ERROR), so it is
# built as an ExternalProject with the same Android toolchain, then linked as a static library.
# Pinned release, static only, no tools, no TurboJPEG/Java. NEON is on for ARM; x86 (emulator)
# has no NASM here, so SIMD stays off.
# ---------------------------------------------------------------------------
include(ExternalProject)

if(ANDROID_ABI MATCHES "x86")
    set(CINERAW_JPEG_SIMD OFF)
else()
    set(CINERAW_JPEG_SIMD ON)
endif()

set(CINERAW_JPEG_PREFIX "${CMAKE_BINARY_DIR}/libjpeg-turbo-install")

set(CINERAW_JPEG_ARGS
    -DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}
    -DANDROID_ABI=${ANDROID_ABI}
    -DANDROID_PLATFORM=${ANDROID_PLATFORM}
    -DCMAKE_BUILD_TYPE=Release
    -DCMAKE_INSTALL_PREFIX=${CINERAW_JPEG_PREFIX}
    -DCMAKE_INSTALL_LIBDIR=lib
    -DENABLE_SHARED=OFF
    -DENABLE_STATIC=ON
    -DWITH_TURBOJPEG=OFF
    -DWITH_TOOLS=OFF
    -DWITH_TESTS=OFF
    -DWITH_JAVA=OFF
    -DWITH_SIMD=${CINERAW_JPEG_SIMD}
)
if(CMAKE_MAKE_PROGRAM)
    list(APPEND CINERAW_JPEG_ARGS -DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM})
endif()

ExternalProject_Add(libjpeg_turbo_ext
    URL https://github.com/libjpeg-turbo/libjpeg-turbo/archive/refs/tags/3.2.2.tar.gz
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE
    CMAKE_ARGS ${CINERAW_JPEG_ARGS}
    BUILD_BYPRODUCTS "${CINERAW_JPEG_PREFIX}/lib/libjpeg.a"
    INSTALL_DIR "${CINERAW_JPEG_PREFIX}"
)

add_library(libjpeg_static STATIC IMPORTED GLOBAL)
# Headers are installed by the ExternalProject, after configure. Add the path on the consumer
# (not on the imported target), because CMake checks imported include paths at configure time.
set_target_properties(libjpeg_static PROPERTIES
    IMPORTED_LOCATION "${CINERAW_JPEG_PREFIX}/lib/libjpeg.a"
)

add_library(cineraw SHARED
    jni_bridge.cpp
    core/histogram.cpp
    core/focus_peaking.cpp
    core/zebra.cpp
    core/wb_kelvin.cpp
    core/raw_thumbnail.cpp
    core/raw_develop.cpp
    core/camera_look.cpp
    core/jpeg_encode.cpp
    core/scopes.cpp
)

add_dependencies(cineraw libjpeg_turbo_ext)

target_include_directories(cineraw PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/core
    ${CINERAW_JPEG_PREFIX}/include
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

target_link_libraries(cineraw PRIVATE
    ${log-lib}
    ${jnigraphics-lib}
    libjpeg_static
)
