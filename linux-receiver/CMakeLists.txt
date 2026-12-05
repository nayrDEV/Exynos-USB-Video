cmake_minimum_required(VERSION 3.18)
project(exynos_xclipse_receiver VERSION 0.2.0 LANGUAGES C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS OFF)

option(TARGET_DESKTOP "Build for Linux Desktop Beta (ThinkPad AMD VA-API + EGL DMA-BUF + SDL2)" ON)
option(TARGET_RADXA   "Build for Radxa ZERO 3W Production (Rockchip MPP + DRM/KMS + evdev)" OFF)

if(TARGET_RADXA)
    set(TARGET_DESKTOP OFF CACHE BOOL "" FORCE)
endif()

find_package(PkgConfig REQUIRED)
find_package(Threads REQUIRED)

pkg_check_modules(LIBUSB REQUIRED IMPORTED_TARGET libusb-1.0)

set(COMMON_SOURCES
    src/main.c
    src/aoa_handshake.c
    src/usb_stream.c
    src/audio_linux.c
    src/input_forwarder.c
)

if(TARGET_RADXA)
    message(STATUS "Configuring receiver for RADXA ZERO 3W (RK3566 RKMPP + DRM/KMS)")
    pkg_check_modules(RKMPP  REQUIRED IMPORTED_TARGET rockchip_mpp)
    pkg_check_modules(LIBDRM REQUIRED IMPORTED_TARGET libdrm)

    add_executable(exynos-xclipse-receiver
        ${COMMON_SOURCES}
        src/decoder_rkmpp.c
    )
    target_compile_definitions(exynos-xclipse-receiver PRIVATE EXD_TARGET_RADXA=1)
    target_link_libraries(exynos-xclipse-receiver PRIVATE
        PkgConfig::LIBUSB
        PkgConfig::RKMPP
        PkgConfig::LIBDRM
        Threads::Threads
        m
    )
else()
    message(STATUS "Configuring receiver for DESKTOP BETA (VA-API + EGL DMA-BUF + SDL2)")
    pkg_check_modules(SDL2    REQUIRED IMPORTED_TARGET sdl2)
    pkg_check_modules(AVCODEC REQUIRED IMPORTED_TARGET libavcodec)
    pkg_check_modules(AVUTIL  REQUIRED IMPORTED_TARGET libavutil)
    pkg_check_modules(EGL     REQUIRED IMPORTED_TARGET egl)
    pkg_check_modules(GLESV2  REQUIRED IMPORTED_TARGET glesv2)
    pkg_check_modules(LIBDRM  REQUIRED IMPORTED_TARGET libdrm)

    add_executable(exynos-xclipse-receiver
        ${COMMON_SOURCES}
        src/decoder_vaapi.c
    )
    target_compile_definitions(exynos-xclipse-receiver PRIVATE EXD_TARGET_DESKTOP=1)
    target_link_libraries(exynos-xclipse-receiver PRIVATE
        PkgConfig::LIBUSB
        PkgConfig::SDL2
        PkgConfig::AVCODEC
        PkgConfig::AVUTIL
        PkgConfig::EGL
        PkgConfig::GLESV2
        PkgConfig::LIBDRM
        Threads::Threads
        m
    )
endif()

target_include_directories(exynos-xclipse-receiver PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/include
)

target_compile_options(exynos-xclipse-receiver PRIVATE
    -Wall -Wextra -Wpedantic -O3 -fno-omit-frame-pointer
)

install(TARGETS exynos-xclipse-receiver RUNTIME DESTINATION bin)
