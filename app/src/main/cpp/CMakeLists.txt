# CineRaw native core — C++23, -O3, NEON where it matters.
cmake_minimum_required(VERSION 3.22.1)
project(cineraw LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(cineraw SHARED
    jni_bridge.cpp
    core/histogram.cpp
    core/focus_peaking.cpp
    core/zebra.cpp
    core/wb_kelvin.cpp
    core/raw_thumbnail.cpp
)

target_include_directories(cineraw PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/core)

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
)
