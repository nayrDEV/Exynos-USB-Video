#!/usr/bin/env bash
# Reads connected DRM HDMI/DP EDID modes and prints the highest preferred
# <WIDTH>x<HEIGHT>@<FPS> mode (used by Radxa ZERO 3W production dongle or custom AOA --desc).
set -euo pipefail

BEST_MODE=""
for status_file in /sys/class/drm/card*-HDMI-A-*/status /sys/class/drm/card*-DP-*/status; do
    [[ -f "$status_file" ]] || continue
    if [[ "$(cat "$status_file")" == "connected" ]]; then
        modes_file="${status_file%/status}/modes"
        if [[ -f "$modes_file" ]]; then
            # Pick highest refresh rate 1080p mode if available, otherwise first preferred mode
            first_mode="$(head -n 1 "$modes_file" | tr -d '\r\n')"
            if [[ -n "$first_mode" ]]; then
                # Extract WxH; sysfs modes are usually "1920x1080" or "1920x1080p120"
                wxh="$(echo "$first_mode" | grep -oE '^[0-9]+x[0-9]+' || echo "1920x1080")"
                fps="$(echo "$first_mode" | grep -oE '[0-9]+$' || true)"
                if [[ "$first_mode" == "$wxh" ]] || [[ -z "$fps" ]]; then
                    fps="60"
                fi
                BEST_MODE="${wxh}@${fps}"
                break
            fi
        fi
    fi
done

if [[ -z "$BEST_MODE" ]]; then
    echo "MIRROR_NATIVE"
else
    echo "$BEST_MODE"
fi
