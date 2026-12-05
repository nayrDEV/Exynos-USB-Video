#ifndef EXYNOS_DISPLAY_ANDROID_INPUT_H
#define EXYNOS_DISPLAY_ANDROID_INPUT_H

#include <math.h>
#include <stdbool.h>
#include <stdint.h>

#include "exd_common.h"

/* Android KeyEvent constants (matching android.view.KeyEvent) */
enum {
    AKEY_UNKNOWN      = 0,
    AKEY_HOME         = 3,
    AKEY_BACK         = 4,
    AKEY_0            = 7,
    AKEY_A            = 29,
    AKEY_COMMA        = 55,
    AKEY_PERIOD       = 56,
    AKEY_ALT_LEFT     = 57,
    AKEY_ALT_RIGHT    = 58,
    AKEY_SHIFT_LEFT   = 59,
    AKEY_SHIFT_RIGHT  = 60,
    AKEY_TAB          = 61,
    AKEY_SPACE        = 62,
    AKEY_ENTER        = 66,
    AKEY_DEL          = 67, /* Backspace */
    AKEY_GRAVE        = 68,
    AKEY_MINUS        = 69,
    AKEY_EQUALS       = 70,
    AKEY_LEFT_BRACKET = 71,
    AKEY_RIGHT_BRACKET= 72,
    AKEY_BACKSLASH    = 73,
    AKEY_SEMICOLON    = 74,
    AKEY_APOSTROPHE   = 75,
    AKEY_SLASH        = 76,
    AKEY_PAGE_UP      = 92,
    AKEY_PAGE_DOWN    = 93,
    AKEY_ESCAPE       = 111,
    AKEY_FORWARD_DEL  = 112,
    AKEY_CTRL_LEFT    = 113,
    AKEY_CTRL_RIGHT   = 114,
    AKEY_CAPS_LOCK    = 115,
    AKEY_META_LEFT    = 117,
    AKEY_META_RIGHT   = 118,
    AKEY_MOVE_HOME    = 122,
    AKEY_MOVE_END     = 123,
    AKEY_INSERT       = 124,
    AKEY_F1           = 131,
    AKEY_DPAD_UP      = 19,
    AKEY_DPAD_DOWN    = 20,
    AKEY_DPAD_LEFT    = 21,
    AKEY_DPAD_RIGHT   = 22,
};

#define AMETA_SHIFT_ON       0x01u
#define AMETA_ALT_ON         0x02u
#define AMETA_ALT_LEFT_ON    0x10u
#define AMETA_ALT_RIGHT_ON   0x20u
#define AMETA_SHIFT_LEFT_ON  0x40u
#define AMETA_SHIFT_RIGHT_ON 0x80u
#define AMETA_CTRL_ON        0x1000u
#define AMETA_CTRL_LEFT_ON   0x2000u
#define AMETA_CTRL_RIGHT_ON  0x4000u
#define AMETA_META_ON        0x10000u

static inline uint8_t exd_dpad_to_hat(bool up, bool down, bool left, bool right) {
    if (up && right)   return 1;
    if (down && right) return 3;
    if (down && left)  return 5;
    if (up && left)    return 7;
    if (up)            return 0;
    if (right)         return 2;
    if (down)          return 4;
    if (left)          return 6;
    return 8; /* Centered / Null */
}

static inline bool exd_map_viewport_norm(const exd_viewport_t *vp,
                                         int wx,
                                         int wy,
                                         int32_t *nx,
                                         int32_t *ny) {
    if (!vp || !nx || !ny || vp->video_w <= 0 || vp->video_h <= 0) {
        return false;
    }
    double rx = (double)(wx - vp->video_x) / (double)vp->video_w;
    double ry = (double)(wy - vp->video_y) / (double)vp->video_h;
    if (rx < 0.0) rx = 0.0;
    if (rx > 1.0) rx = 1.0;
    if (ry < 0.0) ry = 0.0;
    if (ry > 1.0) ry = 1.0;
    *nx = (int32_t)llround(rx * 65535.0);
    *ny = (int32_t)llround(ry * 65535.0);
    return true;
}

#endif /* EXYNOS_DISPLAY_ANDROID_INPUT_H */
