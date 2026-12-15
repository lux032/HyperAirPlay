cmake_minimum_required(VERSION 3.22.1)
project(hyperairplay_zygisk_avsync LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(hyperairplay_avsync SHARED
    src/module.cpp
)

target_include_directories(hyperairplay_avsync
    PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/include
)

target_compile_options(hyperairplay_avsync PRIVATE
    -O2
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -Wall
    -Wextra
)

target_link_options(hyperairplay_avsync PRIVATE
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
)

find_library(log-lib log)
target_link_libraries(hyperairplay_avsync PRIVATE ${log-lib} dl)
