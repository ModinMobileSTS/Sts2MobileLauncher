cmake_minimum_required(VERSION 3.22.1)

project(sts2_re_native LANGUAGES C)

set(CMAKE_C_STANDARD 17)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS ON)

find_package(zstd REQUIRED CONFIG)

add_library(sts2_frame_trace SHARED frame_trace.c)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    add_library(sts2_steam SHARED bionic_steam.c bionic_steam_api.c)
    target_link_libraries(sts2_steam PRIVATE dl log)
endif()

add_library(
    workshop_zstd
    SHARED
    workshop_zstd.c
)

add_library(
    monomod_android_libc_shim
    SHARED
    monomod_android_libc_shim.c
)

target_link_libraries(
    workshop_zstd
    PRIVATE
    zstd::libzstd.a
)

target_link_options(workshop_zstd PRIVATE
    "LINKER:--exclude-libs,libzstd.a"
    "LINKER:-z,max-page-size=16384"
    "LINKER:-z,common-page-size=16384"
)
