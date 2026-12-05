cmake_minimum_required(VERSION 3.18)
project(exynos_xclipse_receiver VERSION 0.4.0 LANGUAGES C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS OFF)

find_package(PkgConfig REQUIRED)
find_package(Threads REQUIRED)

pkg_check_modules(LIBUSB  REQUIRED IMPORTED_TARGET libusb-1.0)
pkg_check_modules(SDL2    REQUIRED IMPORTED_TARGET sdl2)
pkg_check_modules(AVCODEC REQUIRED IMPORTED_TARGET libavcodec)
pkg_check_modules(AVUTIL  REQUIRED IMPORTED_TARGET libavutil)
pkg_check_modules(EGL     REQUIRED IMPORTED_TARGET egl)
pkg_check_modules(GLESV2  REQUIRED IMPORTED_TARGET glesv2)
pkg_check_modules(LIBDRM  REQUIRED IMPORTED_TARGET libdrm)

message(STATUS "Configuring Exynos USB Video Linux Receiver (VA-API + Zero-Copy EGL DMA-BUF + SDL2)")

add_executable(exynos-xclipse-receiver
    src/main.c
    src/aoa_handshake.c
    src/usb_stream.c
    src/audio_linux.c
    src/input_forwarder.c
    src/decoder_vaapi.c
)

target_link_libraries(exynos-xclipse-receiver PRIVATE
    PkgConfig::LIBUSB
    PkgConfig::SDL2
    PkgConfig::AVCODEC
    PkgConfig::AVUTIL
    PkgConfig::EGL
    PkgConfig::GLESV2
    PkgConfig::LIBDRM
    Threads::Threads
    ${CMAKE_DL_LIBS}
    m
)

target_include_directories(exynos-xclipse-receiver PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/include
    ${CMAKE_CURRENT_SOURCE_DIR}/../common
)

target_compile_options(exynos-xclipse-receiver PRIVATE
    -Wall -Wextra -Wpedantic -O3 -fno-omit-frame-pointer
)

install(TARGETS exynos-xclipse-receiver RUNTIME DESTINATION bin)
