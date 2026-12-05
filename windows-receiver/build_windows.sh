#!/usr/bin/env bash
# Cross-compiles standalone ExynosXclipseReceiver.exe (Windows 7 SP1+ x64, zero external DLLs)
set -euo pipefail

export PATH="/home/nayorauraxx/.local/opt/llvm-mingw/bin:$PATH"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
PREFIX="$SCRIPT_DIR/.deps/prefix"
BUILD_DIR="$SCRIPT_DIR/build"
DIST_DIR="$REPO_ROOT/dist"
OUT_EXE="$DIST_DIR/ExynosXclipseReceiver-win64.exe"

mkdir -p "$BUILD_DIR" "$DIST_DIR"

echo "==> Generating native Windows .ico from PNG icon..."
python3 - "$REPO_ROOT/linux-receiver/packaging/exynos-xclipse-receiver.png" "$SCRIPT_DIR/res/app.ico" <<'EOF'
import sys, struct
png = open(sys.argv[1], "rb").read()
# Vista/Win7+ ICO embedding compressed 256x256 PNG directly
header = struct.pack("<HHH", 0, 1, 1)
entry  = struct.pack("<BBBBHHII", 0, 0, 0, 0, 1, 32, len(png), 6 + 16)
open(sys.argv[2], "wb").write(header + entry + png)
EOF

echo "==> Compiling Windows resource file (icon + Win7-Win11 manifest)..."
x86_64-w64-mingw32-windres -i "$SCRIPT_DIR/res/app.rc" -o "$BUILD_DIR/app_res.o"

echo "==> Compiling standalone pure-C11 Windows 7+ receiver (-O3, static libusb + static HEVC FFmpeg)..."
x86_64-w64-mingw32-gcc \
    -std=c11 -O3 -flto -Wall -Wextra \
    -D_WIN32_WINNT=0x0601 -DWINVER=0x0601 \
    -I"$SCRIPT_DIR/include" \
    -I"$REPO_ROOT/common" \
    -I"$PREFIX/include" \
    "$SCRIPT_DIR/src/main_win.c" \
    "$SCRIPT_DIR/src/aoa_win.c" \
    "$SCRIPT_DIR/src/usb_stream_win.c" \
    "$SCRIPT_DIR/src/decoder_win.c" \
    "$SCRIPT_DIR/src/audio_win.c" \
    "$SCRIPT_DIR/src/input_win.c" \
    "$BUILD_DIR/app_res.o" \
    "$PREFIX/lib/libavcodec.a" \
    "$PREFIX/lib/libavutil.a" \
    "$PREFIX/lib/libusb-1.0.a" \
    -Wl,-subsystem,windows \
    -Wl,--major-os-version=6 -Wl,--minor-os-version=1 \
    -Wl,--major-subsystem-version=6 -Wl,--minor-subsystem-version=1 \
    -static \
    -luser32 -lgdi32 -lshell32 -lwinmm -lole32 -luuid -lsetupapi -ladvapi32 -lbcrypt -lkernel32 \
    -o "$OUT_EXE"

x86_64-w64-mingw32-strip -s "$OUT_EXE"
ls -lh "$OUT_EXE"
echo "==> Auditing DLL import table for Windows 7 SP1 compatibility:"
x86_64-w64-mingw32-objdump -p "$OUT_EXE" | grep "DLL Name:" || true
