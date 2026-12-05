/*
 * Headless C11 verification suite for shared protocol & input math headers.
 * Compiled & executed natively on Linux (gcc -Werror) AND cross-compiled for Windows (MinGW + Wine).
 */
#include <assert.h>
#include <stdio.h>
#include <string.h>

#include "android_input.h"

int main(void) {
    /* 1. Wire protocol exact packed sizes */
    assert(sizeof(exd_packet_header_t) == 24);
    assert(sizeof(exd_video_config_t) == 16);
    assert(sizeof(exd_audio_config_t) == 12);
    assert(sizeof(exd_hid_mouse_t) == 20);
    assert(sizeof(exd_hid_key_t) == 12);
    assert(sizeof(exd_aoa_gamepad_report_t) == 13);

    /* 2. D-pad -> 8-way HID hat switch (0..7 + 8 centered) */
    assert(exd_dpad_to_hat(false, false, false, false) == 8);
    assert(exd_dpad_to_hat(true,  false, false, false) == 0);
    assert(exd_dpad_to_hat(true,  false, false, true)  == 1);
    assert(exd_dpad_to_hat(false, false, false, true)  == 2);
    assert(exd_dpad_to_hat(false, true,  false, true)  == 3);
    assert(exd_dpad_to_hat(false, true,  false, false) == 4);
    assert(exd_dpad_to_hat(false, true,  true,  false) == 5);
    assert(exd_dpad_to_hat(false, false, true,  false) == 6);
    assert(exd_dpad_to_hat(true,  false, true,  false) == 7);

    /* 3. Viewport coordinate normalization + letterbox/pillarbox clamping */
    exd_viewport_t vp = {
        .video_x = 460, .video_y = 0,
        .video_w = 1000, .video_h = 1080,
        .source_w = 1080, .source_h = 2340
    };
    int32_t nx = -1, ny = -1;

    /* Left pillarbox clamp -> 0 */
    assert(exd_map_viewport_norm(&vp, 100, 540, &nx, &ny));
    assert(nx == 0 && ny == 32768);

    /* Right pillarbox clamp -> 65535 */
    assert(exd_map_viewport_norm(&vp, 1900, 1080, &nx, &ny));
    assert(nx == 65535 && ny == 65535);

    /* Exact center -> (32768, 32768) */
    assert(exd_map_viewport_norm(&vp, 960, 540, &nx, &ny));
    assert(nx == 32768 && ny == 32768);

    /* Invalid / zero viewport must fail safely */
    exd_viewport_t empty = {0};
    assert(!exd_map_viewport_norm(&empty, 100, 100, &nx, &ny));
    assert(!exd_map_viewport_norm(NULL, 100, 100, &nx, &ny));

    /* 4. Keycode & metastate invariants */
    assert(AKEY_A == 29 && AKEY_0 == 7 && AKEY_ENTER == 66 && AKEY_ESCAPE == 111);
    assert((AMETA_CTRL_ON | AMETA_CTRL_LEFT_ON) == 0x3000u);

    /* 5. High-precision sliding-window FPS meter (500 ms window, 250 ms title refresh) */
    assert(EXD_TITLE_INTERVAL_NS == 250000000ULL);
    exd_fps_meter_t meter;
    exd_fps_meter_reset(&meter);
    double fps = 0.0;
    uint64_t t = 1000000000ULL;
    /* Steady 120.00 Hz across 400 frames (wraps 256-slot ring cleanly) */
    for (int i = 0; i < 400; i++) {
        fps = exd_fps_meter_tick(&meter, t + (uint64_t)i * 8333333ULL);
    }
    assert(fps > 119.9 && fps < 120.1);

    /* Reset + steady 60.00 Hz */
    exd_fps_meter_reset(&meter);
    for (int i = 0; i < 60; i++) {
        fps = exd_fps_meter_tick(&meter, t + (uint64_t)i * 16666667ULL);
    }
    assert(fps > 59.9 && fps < 60.1);

    /* Idle 2.00 Hz keepalive (1 frame every 500 ms) */
    exd_fps_meter_reset(&meter);
    (void)exd_fps_meter_tick(&meter, t);
    fps = exd_fps_meter_tick(&meter, t + 500000000ULL);
    assert(fps > 1.99 && fps < 2.01);

    printf("ALL C11 HEADLESS TESTS PASSED (protocol + dpad_hat + viewport_norm + keycodes + fps_meter)\n");
    return 0;
}
