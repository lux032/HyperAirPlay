cmake_minimum_required(VERSION 3.22.1)
project(hyperairplay LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(AIRPLAY_BUILD_EXAMPLE OFF CACHE BOOL "" FORCE)
set(AIRPLAY_BUILD_TESTS   OFF CACHE BOOL "" FORCE)
set(AIRPLAY_BUILD_QT_HOST OFF CACHE BOOL "" FORCE)
set(AIRPLAY_SANITIZE      OFF CACHE BOOL "" FORCE)

add_subdirectory(airplay2-sender-cpp)

add_library(hyperairplay SHARED
    hyperairplay_jni.cpp
)

target_include_directories(hyperairplay
    PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../zygisk-avsync/include
)

find_library(log-lib log)

target_link_libraries(hyperairplay
    PRIVATE
    raop_sender
    ${log-lib}
)
