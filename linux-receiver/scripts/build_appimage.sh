#!/usr/bin/env bash
# Builds a portable x86_64 AppImage for Exynos Xclipse USB Display Receiver
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RECEIVER_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$RECEIVER_DIR/.." && pwd)"
BUILD_DIR="$RECEIVER_DIR/build"
APPDIR="$RECEIVER_DIR/AppDir"
DIST_DIR="$REPO_ROOT/dist"
OUT_APPIMAGE="$DIST_DIR/ExynosXclipseReceiver-x86_64.AppImage"

mkdir -p "$DIST_DIR"

echo "==> Configuring & building exynos-xclipse-receiver (Desktop VA-API + EGL DMA-BUF)..."
cmake -S "$RECEIVER_DIR" -B "$BUILD_DIR" -G Ninja -DTARGET_DESKTOP=ON -DCMAKE_BUILD_TYPE=Release
cmake --build "$BUILD_DIR"

echo "==> Assembling AppDir..."
rm -rf "$APPDIR"
mkdir -p "$APPDIR/usr/bin" "$APPDIR/usr/lib" "$APPDIR/usr/share/applications" \
         "$APPDIR/usr/share/icons/hicolor/scalable/apps" \
         "$APPDIR/usr/share/icons/hicolor/256x256/apps"

cp "$BUILD_DIR/exynos-xclipse-receiver" "$APPDIR/usr/bin/"
chmod +x "$APPDIR/usr/bin/exynos-xclipse-receiver"
cp "$RECEIVER_DIR/packaging/exynos-xclipse-receiver.desktop" "$APPDIR/"
cp "$RECEIVER_DIR/packaging/exynos-xclipse-receiver.desktop" "$APPDIR/usr/share/applications/"
cp "$RECEIVER_DIR/packaging/exynos-xclipse-receiver.svg" "$APPDIR/"
cp "$RECEIVER_DIR/packaging/exynos-xclipse-receiver.svg" "$APPDIR/usr/share/icons/hicolor/scalable/apps/"
cp "$RECEIVER_DIR/packaging/exynos-xclipse-receiver.png" "$APPDIR/"
cp "$RECEIVER_DIR/packaging/exynos-xclipse-receiver.png" "$APPDIR/.DirIcon"
cp "$RECEIVER_DIR/packaging/exynos-xclipse-receiver.png" "$APPDIR/usr/share/icons/hicolor/256x256/apps/"

# Bundle non-core runtime libraries (excluding glibc, libstdc++, GLib/GIO, and Mesa/EGL/DRM/VA/Wayland/X11
# which MUST come from the host OS/GPU stack for Radeon Vega 8 VA-API + DMA-BUF compatibility).
EXCLUDE_REGEX='^(ld-linux|libc\.so|libm\.so|libmvec\.so|libdl\.so|librt\.so|libpthread\.so|libgcc_s\.so|libstdc\+\+\.so|libGL|libEGL|libGLES|libdrm|libva|libgbm|libwayland|libX11|libxcb|libxkbcommon|libvulkan|libasound|libpulse|libpipewire|libdbus|libsystemd|libudev|libresolv|libnss|libz\.so|libzstd|libexpat|libffi|libglib|libgobject|libgio|libgmodule|libmount|libblkid|libfontconfig|libfreetype|libharfbuzz|libOpenCL)'

copy_deps() {
    local bin="$1"
    ldd "$bin" 2>/dev/null | awk '/=> \// {print $3}' | while read -r lib; do
        local base
        base="$(basename "$lib")"
        if [[ "$base" =~ $EXCLUDE_REGEX ]]; then
            continue
        fi
        if [[ ! -f "$APPDIR/usr/lib/$base" ]]; then
            cp -L "$lib" "$APPDIR/usr/lib/$base"
            copy_deps "$lib"
        fi
    done
}
copy_deps "$APPDIR/usr/bin/exynos-xclipse-receiver"

cat > "$APPDIR/AppRun" <<'EOF'
#!/usr/bin/env bash
HERE="$(dirname "$(readlink -f "$0")")"
export LD_LIBRARY_PATH="$HERE/usr/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
# Prefer native Wayland when running on a Wayland compositor, fallback cleanly to X11+EGL
export SDL_VIDEO_X11_FORCE_EGL=1
exec "$HERE/usr/bin/exynos-xclipse-receiver" "$@"
EOF
chmod +x "$APPDIR/AppRun"

APPIMAGETOOL="${APPIMAGETOOL:-}"
if [[ -z "$APPIMAGETOOL" ]]; then
    if command -v appimagetool >/dev/null 2>&1; then
        APPIMAGETOOL="$(command -v appimagetool)"
    elif [[ -x "$RECEIVER_DIR/.tools/appimagetool-x86_64.AppImage" ]]; then
        APPIMAGETOOL="$RECEIVER_DIR/.tools/appimagetool-x86_64.AppImage"
    fi
fi

if [[ -z "$APPIMAGETOOL" ]]; then
    echo "ERROR: appimagetool not found. Place appimagetool-x86_64.AppImage in linux-receiver/.tools/ or set APPIMAGETOOL." >&2
    exit 1
fi

RUNTIME_ARGS=()
if [[ -f "$RECEIVER_DIR/.tools/runtime-x86_64" ]]; then
    RUNTIME_ARGS+=(--runtime-file "$RECEIVER_DIR/.tools/runtime-x86_64")
fi

echo "==> Packing $OUT_APPIMAGE ..."
ARCH=x86_64 "$APPIMAGETOOL" --appimage-extract-and-run --no-appstream "${RUNTIME_ARGS[@]}" "$APPDIR" "$OUT_APPIMAGE"
chmod +x "$OUT_APPIMAGE"
echo "==> Done: $OUT_APPIMAGE"
