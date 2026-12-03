#define _POSIX_C_SOURCE 200809L

#include "receiver.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef EXD_TARGET_DESKTOP
#include <SDL2/SDL.h>
#else
#include <dirent.h>
#include <fcntl.h>
#include <linux/input.h>
#include <unistd.h>
#endif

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

#define AMETA_ALT_ON        0x02u
#define AMETA_ALT_LEFT_ON   0x10u
#define AMETA_ALT_RIGHT_ON  0x20u
#define AMETA_SHIFT_ON      0x01u
#define AMETA_SHIFT_LEFT_ON 0x40u
#define AMETA_SHIFT_RIGHT_ON 0x80u
#define AMETA_CTRL_ON       0x1000u
#define AMETA_CTRL_LEFT_ON  0x2000u
#define AMETA_CTRL_RIGHT_ON 0x4000u
#define AMETA_META_ON       0x10000u

#ifdef EXD_TARGET_DESKTOP

struct exd_input {
    exd_config_t      cfg;
    exd_aoa_device_t *aoa_dev;
    exd_usb_stream_t *stream;
    exd_decoder_t    *dec;

    bool              touch_mouse;
    uint8_t           mouse_buttons;

    /* Active SDL GameController -> AOA 2.0 native kernel HID Gamepad */
    SDL_GameController       *pad;
    SDL_JoystickID            pad_instance_id;
    exd_aoa_gamepad_report_t  pad_state;
    bool                      pad_dirty;
};

static uint32_t sdl_scancode_to_android(SDL_Scancode sc) {
    if (sc >= SDL_SCANCODE_A && sc <= SDL_SCANCODE_Z) {
        return (uint32_t)(AKEY_A + (sc - SDL_SCANCODE_A));
    }
    if (sc >= SDL_SCANCODE_1 && sc <= SDL_SCANCODE_9) {
        return (uint32_t)(AKEY_0 + 1 + (sc - SDL_SCANCODE_1));
    }
    if (sc == SDL_SCANCODE_0) return AKEY_0;
    if (sc >= SDL_SCANCODE_F1 && sc <= SDL_SCANCODE_F12) {
        return (uint32_t)(AKEY_F1 + (sc - SDL_SCANCODE_F1));
    }

    switch (sc) {
        case SDL_SCANCODE_RETURN:
        case SDL_SCANCODE_KP_ENTER:     return AKEY_ENTER;
        case SDL_SCANCODE_ESCAPE:       return AKEY_ESCAPE;
        case SDL_SCANCODE_BACKSPACE:    return AKEY_DEL;
        case SDL_SCANCODE_TAB:          return AKEY_TAB;
        case SDL_SCANCODE_SPACE:        return AKEY_SPACE;
        case SDL_SCANCODE_MINUS:        return AKEY_MINUS;
        case SDL_SCANCODE_EQUALS:       return AKEY_EQUALS;
        case SDL_SCANCODE_LEFTBRACKET:  return AKEY_LEFT_BRACKET;
        case SDL_SCANCODE_RIGHTBRACKET: return AKEY_RIGHT_BRACKET;
        case SDL_SCANCODE_BACKSLASH:    return AKEY_BACKSLASH;
        case SDL_SCANCODE_SEMICOLON:    return AKEY_SEMICOLON;
        case SDL_SCANCODE_APOSTROPHE:   return AKEY_APOSTROPHE;
        case SDL_SCANCODE_GRAVE:        return AKEY_GRAVE;
        case SDL_SCANCODE_COMMA:        return AKEY_COMMA;
        case SDL_SCANCODE_PERIOD:       return AKEY_PERIOD;
        case SDL_SCANCODE_SLASH:        return AKEY_SLASH;
        case SDL_SCANCODE_CAPSLOCK:     return AKEY_CAPS_LOCK;
        case SDL_SCANCODE_INSERT:       return AKEY_INSERT;
        case SDL_SCANCODE_HOME:         return AKEY_MOVE_HOME;
        case SDL_SCANCODE_PAGEUP:       return AKEY_PAGE_UP;
        case SDL_SCANCODE_DELETE:       return AKEY_FORWARD_DEL;
        case SDL_SCANCODE_END:          return AKEY_MOVE_END;
        case SDL_SCANCODE_PAGEDOWN:     return AKEY_PAGE_DOWN;
        case SDL_SCANCODE_RIGHT:        return AKEY_DPAD_RIGHT;
        case SDL_SCANCODE_LEFT:         return AKEY_DPAD_LEFT;
        case SDL_SCANCODE_DOWN:         return AKEY_DPAD_DOWN;
        case SDL_SCANCODE_UP:           return AKEY_DPAD_UP;
        case SDL_SCANCODE_LCTRL:        return AKEY_CTRL_LEFT;
        case SDL_SCANCODE_RCTRL:        return AKEY_CTRL_RIGHT;
        case SDL_SCANCODE_LSHIFT:       return AKEY_SHIFT_LEFT;
        case SDL_SCANCODE_RSHIFT:       return AKEY_SHIFT_RIGHT;
        case SDL_SCANCODE_LALT:         return AKEY_ALT_LEFT;
        case SDL_SCANCODE_RALT:         return AKEY_ALT_RIGHT;
        case SDL_SCANCODE_LGUI:         return AKEY_META_LEFT;
        case SDL_SCANCODE_RGUI:         return AKEY_META_RIGHT;
        case SDL_SCANCODE_AC_BACK:      return AKEY_BACK;
        case SDL_SCANCODE_AC_HOME:      return AKEY_HOME;
        default:                        return AKEY_UNKNOWN;
    }
}

static uint32_t sdl_mod_to_android_meta(uint16_t mod) {
    uint32_t m = 0;
    if (mod & KMOD_LSHIFT) m |= AMETA_SHIFT_ON | AMETA_SHIFT_LEFT_ON;
    if (mod & KMOD_RSHIFT) m |= AMETA_SHIFT_ON | AMETA_SHIFT_RIGHT_ON;
    if (mod & KMOD_LCTRL)  m |= AMETA_CTRL_ON  | AMETA_CTRL_LEFT_ON;
    if (mod & KMOD_RCTRL)  m |= AMETA_CTRL_ON  | AMETA_CTRL_RIGHT_ON;
    if (mod & KMOD_LALT)   m |= AMETA_ALT_ON   | AMETA_ALT_LEFT_ON;
    if (mod & KMOD_RALT)   m |= AMETA_ALT_ON   | AMETA_ALT_RIGHT_ON;
    if (mod & KMOD_GUI)    m |= AMETA_META_ON;
    return m;
}

static uint8_t sdl_button_to_mask(uint8_t sdl_btn) {
    switch (sdl_btn) {
        case SDL_BUTTON_LEFT:   return EXD_MOUSE_BTN_LEFT;
        case SDL_BUTTON_RIGHT:  return EXD_MOUSE_BTN_RIGHT;
        case SDL_BUTTON_MIDDLE: return EXD_MOUSE_BTN_MIDDLE;
        case SDL_BUTTON_X1:     return EXD_MOUSE_BTN_BACK;
        case SDL_BUTTON_X2:     return EXD_MOUSE_BTN_FORWARD;
        default:                return 0;
    }
}

static bool map_window_to_norm(exd_input_t *inp, int wx, int wy, int32_t *nx, int32_t *ny) {
    if (!inp->dec) return false;
    exd_viewport_t vp;
    decoder_get_viewport(inp->dec, &vp);
    if (vp.video_w <= 0 || vp.video_h <= 0) {
        return false;
    }
    double rx = (double)(wx - vp.video_x) / (double)vp.video_w;
    double ry = (double)(wy - vp.video_y) / (double)vp.video_h;
    if (rx < 0.0) rx = 0.0;
    if (rx > 1.0) rx = 1.0;
    if (ry < 0.0) ry = 0.0;
    if (ry > 1.0) ry = 1.0;
    *nx = (int32_t)llround(rx * 65535.0);
    *ny = (int32_t)llround(ry * 65535.0);
    return true;
}

static void send_mouse_pkt(exd_input_t *inp,
                           uint8_t action,
                           int wx,
                           int wy,
                           int32_t vscroll,
                           int32_t hscroll) {
    if (!inp->stream) return;
    int32_t nx = 0, ny = 0;
    if (!map_window_to_norm(inp, wx, wy, &nx, &ny)) {
        return;
    }
    exd_hid_mouse_t pkt;
    pkt.action  = action;
    pkt.buttons = inp->mouse_buttons;
    pkt.flags   = (uint16_t)(EXD_MOUSE_FLAG_ABS | (inp->touch_mouse ? EXD_MOUSE_FLAG_TOUCH : 0u));
    pkt.x       = nx;
    pkt.y       = ny;
    pkt.vscroll = vscroll;
    pkt.hscroll = hscroll;
    usb_stream_send_packet(inp->stream, EXD_PKT_HID_MOUSE, EXD_FLAG_NONE, &pkt, sizeof(pkt));
}

static uint8_t dpad_to_hat(bool up, bool down, bool left, bool right) {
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

static void refresh_and_send_gamepad(exd_input_t *inp) {
    if (!inp->pad || !inp->aoa_dev || !inp->aoa_dev->gamepad_hid_registered) {
        return;
    }

    exd_aoa_gamepad_report_t r;
    memset(&r, 0, sizeof(r));

    uint16_t b = 0;
    /* Mapping aligned with Android Generic.kl BTN_A..BTN_THUMBR */
    if (SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_A))             b |= (1u << 0);
    if (SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_B))             b |= (1u << 1);
    if (SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_X))             b |= (1u << 3);
    if (SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_Y))             b |= (1u << 4);
    if (SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_LEFTSHOULDER))  b |= (1u << 6);
    if (SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_RIGHTSHOULDER)) b |= (1u << 7);
    if (SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_BACK))          b |= (1u << 10);
    if (SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_START))         b |= (1u << 11);
    if (SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_GUIDE))         b |= (1u << 12);
    if (SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_LEFTSTICK))     b |= (1u << 13);
    if (SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_RIGHTSTICK))    b |= (1u << 14);
    r.buttons = b;

    r.hat = dpad_to_hat(
        SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_DPAD_UP) != 0,
        SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_DPAD_DOWN) != 0,
        SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_DPAD_LEFT) != 0,
        SDL_GameControllerGetButton(inp->pad, SDL_CONTROLLER_BUTTON_DPAD_RIGHT) != 0
    );

    r.lx = SDL_GameControllerGetAxis(inp->pad, SDL_CONTROLLER_AXIS_LEFTX);
    r.ly = SDL_GameControllerGetAxis(inp->pad, SDL_CONTROLLER_AXIS_LEFTY);
    r.rx = SDL_GameControllerGetAxis(inp->pad, SDL_CONTROLLER_AXIS_RIGHTX);
    r.ry = SDL_GameControllerGetAxis(inp->pad, SDL_CONTROLLER_AXIS_RIGHTY);

    int lt = SDL_GameControllerGetAxis(inp->pad, SDL_CONTROLLER_AXIS_TRIGGERLEFT);
    int rt = SDL_GameControllerGetAxis(inp->pad, SDL_CONTROLLER_AXIS_TRIGGERRIGHT);
    r.lt = (uint8_t)(lt > 0 ? (lt >> 7) : 0);
    r.rt = (uint8_t)(rt > 0 ? (rt >> 7) : 0);

    if (memcmp(&r, &inp->pad_state, sizeof(r)) != 0) {
        inp->pad_state = r;
        aoa_hid_send_gamepad_report(inp->aoa_dev, &r);
    }
}

static void open_first_available_gamepad(exd_input_t *inp) {
    if (inp->pad) return;
    int num = SDL_NumJoysticks();
    for (int i = 0; i < num; i++) {
        if (SDL_IsGameController(i)) {
            SDL_GameController *c = SDL_GameControllerOpen(i);
            if (c) {
                inp->pad = c;
                inp->pad_instance_id = SDL_JoystickInstanceID(SDL_GameControllerGetJoystick(c));
                memset(&inp->pad_state, 0, sizeof(inp->pad_state));
                inp->pad_state.hat = 8;
                fprintf(stderr, "[INPUT] Gamepad attached: %s\n", SDL_GameControllerName(c));
                if (inp->aoa_dev) {
                    aoa_hid_register_gamepad(inp->aoa_dev, AOA_HID_ID_GAMEPAD_BASE);
                }
                break;
            }
        }
    }
}

exd_input_t *input_create(const exd_config_t *cfg) {
    exd_input_t *inp = (exd_input_t *)calloc(1, sizeof(*inp));
    if (!inp) return NULL;
    if (cfg) {
        inp->cfg = *cfg;
        inp->touch_mouse = cfg->touch_mouse;
    }
    inp->pad_state.hat = 8;
    open_first_available_gamepad(inp);
    return inp;
}

void input_destroy(exd_input_t *inp) {
    if (!inp) return;
    input_unbind_session(inp);
    if (inp->pad) {
        SDL_GameControllerClose(inp->pad);
        inp->pad = NULL;
    }
    free(inp);
}

void input_bind_session(exd_input_t *inp,
                        exd_aoa_device_t *aoa_dev,
                        exd_usb_stream_t *stream,
                        exd_decoder_t *dec) {
    if (!inp) return;
    inp->aoa_dev = aoa_dev;
    inp->stream = stream;
    inp->dec = dec;
    if (inp->pad && inp->aoa_dev) {
        aoa_hid_register_gamepad(inp->aoa_dev, AOA_HID_ID_GAMEPAD_BASE);
    }
}

void input_unbind_session(exd_input_t *inp) {
    if (!inp) return;
    if (inp->aoa_dev && inp->aoa_dev->gamepad_hid_registered) {
        aoa_hid_unregister_gamepad(inp->aoa_dev);
    }
    inp->aoa_dev = NULL;
    inp->stream = NULL;
}

bool input_poll(exd_input_t *inp) {
    if (!inp) return false;

    SDL_Event ev;
    bool pad_event = false;

    while (SDL_PollEvent(&ev)) {
        switch (ev.type) {
            case SDL_QUIT:
                return false;

            case SDL_CONTROLLERDEVICEADDED:
                open_first_available_gamepad(inp);
                break;

            case SDL_CONTROLLERDEVICEREMOVED:
                if (inp->pad && ev.cdevice.which == inp->pad_instance_id) {
                    fprintf(stderr, "[INPUT] Gamepad detached\n");
                    SDL_GameControllerClose(inp->pad);
                    inp->pad = NULL;
                    if (inp->aoa_dev) {
                        aoa_hid_unregister_gamepad(inp->aoa_dev);
                    }
                }
                break;

            case SDL_CONTROLLERAXISMOTION:
            case SDL_CONTROLLERBUTTONDOWN:
            case SDL_CONTROLLERBUTTONUP:
                pad_event = true;
                break;

            case SDL_KEYDOWN:
            case SDL_KEYUP: {
                bool down = (ev.type == SDL_KEYDOWN);
                bool rctrl = (ev.key.keysym.mod & KMOD_RCTRL) != 0;

                /* Local receiver hotkeys (F11 or Right-Ctrl + F/B/R/T/Q) */
                if (down && !ev.key.repeat) {
                    if (ev.key.keysym.scancode == SDL_SCANCODE_F11 ||
                        (rctrl && ev.key.keysym.scancode == SDL_SCANCODE_F)) {
                        if (inp->dec) decoder_toggle_fullscreen(inp->dec);
                        break;
                    }
                    if (rctrl && ev.key.keysym.scancode == SDL_SCANCODE_B) {
                        if (inp->stream) usb_stream_toggle_benchmark(inp->stream, 2);
                        fprintf(stderr, "[INPUT] Toggled phone latency benchmark overlay\n");
                        break;
                    }
                    if (rctrl && ev.key.keysym.scancode == SDL_SCANCODE_R) {
                        if (inp->stream) usb_stream_request_idr(inp->stream);
                        fprintf(stderr, "[INPUT] Requested manual IDR sync frame\n");
                        break;
                    }
                    if (rctrl && ev.key.keysym.scancode == SDL_SCANCODE_T) {
                        inp->touch_mouse = !inp->touch_mouse;
                        fprintf(stderr, "[INPUT] Pointer injection mode: %s\n",
                                inp->touch_mouse ? "TOUCHSCREEN" : "MOUSE");
                        break;
                    }
                    if (rctrl && ev.key.keysym.scancode == SDL_SCANCODE_Q) {
                        return false;
                    }
                }

                if (inp->stream) {
                    uint32_t akey = sdl_scancode_to_android(ev.key.keysym.scancode);
                    if (akey != AKEY_UNKNOWN) {
                        exd_hid_key_t kpkt;
                        kpkt.action = down ? EXD_KEY_DOWN : EXD_KEY_UP;
                        kpkt.repeat = ev.key.repeat ? 1u : 0u;
                        kpkt.reserved = 0;
                        kpkt.android_keycode = akey;
                        kpkt.metastate = sdl_mod_to_android_meta(ev.key.keysym.mod);
                        usb_stream_send_packet(inp->stream, EXD_PKT_HID_KEY, EXD_FLAG_NONE,
                                               &kpkt, sizeof(kpkt));
                    }
                }
                break;
            }

            case SDL_MOUSEMOTION: {
                uint8_t act = (inp->mouse_buttons != 0) ? EXD_MOUSE_MOVE : EXD_MOUSE_HOVER;
                if (!inp->touch_mouse || inp->mouse_buttons != 0) {
                    send_mouse_pkt(inp, act, ev.motion.x, ev.motion.y, 0, 0);
                }
                break;
            }

            case SDL_MOUSEBUTTONDOWN:
            case SDL_MOUSEBUTTONUP: {
                uint8_t mask = sdl_button_to_mask(ev.button.button);
                if (ev.type == SDL_MOUSEBUTTONDOWN) {
                    inp->mouse_buttons |= mask;
                    send_mouse_pkt(inp, EXD_MOUSE_DOWN, ev.button.x, ev.button.y, 0, 0);
                } else {
                    inp->mouse_buttons &= (uint8_t)~mask;
                    send_mouse_pkt(inp, EXD_MOUSE_UP, ev.button.x, ev.button.y, 0, 0);
                }
                break;
            }

            case SDL_MOUSEWHEEL: {
                int mx = 0, my = 0;
                SDL_GetMouseState(&mx, &my);
                send_mouse_pkt(inp, EXD_MOUSE_SCROLL, mx, my,
                               ev.wheel.y * 120, ev.wheel.x * 120);
                break;
            }

            default:
                break;
        }
    }

    if (pad_event) {
        refresh_and_send_gamepad(inp);
    }
    return true;
}

#else /* EXD_TARGET_RADXA: Headless Linux evdev (/dev/input/event*) */

#define MAX_EVDEV_FDS 16

struct exd_input {
    exd_config_t      cfg;
    exd_aoa_device_t *aoa_dev;
    exd_usb_stream_t *stream;
    exd_decoder_t    *dec;
    int               fds[MAX_EVDEV_FDS];
    int               num_fds;
    int32_t           cur_x;
    int32_t           cur_y;
    uint8_t           mouse_buttons;
    exd_aoa_gamepad_report_t pad_state;
    bool              has_gamepad;
};

static uint32_t evdev_code_to_android(uint16_t code) {
    switch (code) {
        case KEY_ESC:       return AKEY_ESCAPE;
        case KEY_ENTER:     return AKEY_ENTER;
        case KEY_BACKSPACE: return AKEY_DEL;
        case KEY_TAB:       return AKEY_TAB;
        case KEY_SPACE:     return AKEY_SPACE;
        case KEY_UP:        return AKEY_DPAD_UP;
        case KEY_DOWN:      return AKEY_DPAD_DOWN;
        case KEY_LEFT:      return AKEY_DPAD_LEFT;
        case KEY_RIGHT:     return AKEY_DPAD_RIGHT;
        case KEY_HOME:      return AKEY_HOME;
        case KEY_BACK:      return AKEY_BACK;
        default:            return AKEY_UNKNOWN;
    }
}

exd_input_t *input_create(const exd_config_t *cfg) {
    exd_input_t *inp = (exd_input_t *)calloc(1, sizeof(*inp));
    if (!inp) return NULL;
    if (cfg) inp->cfg = *cfg;
    inp->cur_x = 32768;
    inp->cur_y = 32768;
    inp->pad_state.hat = 8;

    DIR *dir = opendir("/dev/input");
    if (dir) {
        struct dirent *de;
        while ((de = readdir(dir)) != NULL && inp->num_fds < MAX_EVDEV_FDS) {
            if (strncmp(de->d_name, "event", 5) != 0) continue;
            char path[64];
            snprintf(path, sizeof(path), "/dev/input/%s", de->d_name);
            int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
            if (fd >= 0) {
                inp->fds[inp->num_fds++] = fd;
            }
        }
        closedir(dir);
    }
    fprintf(stderr, "[EVDEV] Monitoring %d input devices on Radxa\n", inp->num_fds);
    return inp;
}

void input_destroy(exd_input_t *inp) {
    if (!inp) return;
    input_unbind_session(inp);
    for (int i = 0; i < inp->num_fds; i++) {
        close(inp->fds[i]);
    }
    free(inp);
}

void input_bind_session(exd_input_t *inp,
                        exd_aoa_device_t *aoa_dev,
                        exd_usb_stream_t *stream,
                        exd_decoder_t *dec) {
    if (!inp) return;
    inp->aoa_dev = aoa_dev;
    inp->stream = stream;
    inp->dec = dec;
    if (inp->aoa_dev) {
        aoa_hid_register_gamepad(inp->aoa_dev, AOA_HID_ID_GAMEPAD_BASE);
        inp->has_gamepad = true;
    }
}

void input_unbind_session(exd_input_t *inp) {
    if (!inp) return;
    if (inp->aoa_dev && inp->aoa_dev->gamepad_hid_registered) {
        aoa_hid_unregister_gamepad(inp->aoa_dev);
    }
    inp->aoa_dev = NULL;
    inp->stream = NULL;
}

bool input_poll(exd_input_t *inp) {
    if (!inp) return false;
    struct input_event ev;
    bool pad_dirty = false;

    for (int i = 0; i < inp->num_fds; i++) {
        while (read(inp->fds[i], &ev, sizeof(ev)) == (ssize_t)sizeof(ev)) {
            if (!inp->stream) continue;
            if (ev.type == EV_REL) {
                if (ev.code == REL_X) inp->cur_x += ev.value * 40;
                else if (ev.code == REL_Y) inp->cur_y += ev.value * 40;
                if (inp->cur_x < 0) inp->cur_x = 0;
                if (inp->cur_x > 65535) inp->cur_x = 65535;
                if (inp->cur_y < 0) inp->cur_y = 0;
                if (inp->cur_y > 65535) inp->cur_y = 65535;

                exd_hid_mouse_t mp = {
                    .action = (ev.code == REL_WHEEL) ? EXD_MOUSE_SCROLL :
                              (inp->mouse_buttons ? EXD_MOUSE_MOVE : EXD_MOUSE_HOVER),
                    .buttons = inp->mouse_buttons,
                    .flags = EXD_MOUSE_FLAG_ABS,
                    .x = inp->cur_x,
                    .y = inp->cur_y,
                    .vscroll = (ev.code == REL_WHEEL) ? ev.value * 120 : 0,
                    .hscroll = 0,
                };
                usb_stream_send_packet(inp->stream, EXD_PKT_HID_MOUSE, EXD_FLAG_NONE,
                                       &mp, sizeof(mp));
            } else if (ev.type == EV_KEY) {
                if (ev.code == BTN_LEFT || ev.code == BTN_RIGHT || ev.code == BTN_MIDDLE) {
                    uint8_t mask = (ev.code == BTN_LEFT) ? EXD_MOUSE_BTN_LEFT :
                                   (ev.code == BTN_RIGHT) ? EXD_MOUSE_BTN_RIGHT : EXD_MOUSE_BTN_MIDDLE;
                    if (ev.value) inp->mouse_buttons |= mask;
                    else inp->mouse_buttons &= (uint8_t)~mask;
                    exd_hid_mouse_t mp = {
                        .action = ev.value ? EXD_MOUSE_DOWN : EXD_MOUSE_UP,
                        .buttons = inp->mouse_buttons,
                        .flags = EXD_MOUSE_FLAG_ABS,
                        .x = inp->cur_x,
                        .y = inp->cur_y,
                    };
                    usb_stream_send_packet(inp->stream, EXD_PKT_HID_MOUSE, EXD_FLAG_NONE,
                                           &mp, sizeof(mp));
                } else if (ev.code >= BTN_SOUTH && ev.code <= BTN_THUMBR) {
                    uint16_t bit = (uint16_t)(ev.code - BTN_SOUTH);
                    if (bit < 16) {
                        if (ev.value) inp->pad_state.buttons |= (uint16_t)(1u << bit);
                        else inp->pad_state.buttons &= (uint16_t)~(1u << bit);
                        pad_dirty = true;
                    }
                } else {
                    uint32_t akey = evdev_code_to_android(ev.code);
                    if (akey != AKEY_UNKNOWN) {
                        exd_hid_key_t kp = {
                            .action = ev.value ? EXD_KEY_DOWN : EXD_KEY_UP,
                            .repeat = (ev.value == 2) ? 1u : 0u,
                            .android_keycode = akey,
                            .metastate = 0,
                        };
                        usb_stream_send_packet(inp->stream, EXD_PKT_HID_KEY, EXD_FLAG_NONE,
                                               &kp, sizeof(kp));
                    }
                }
            } else if (ev.type == EV_ABS) {
                if (ev.code == ABS_X)  { inp->pad_state.lx = (int16_t)ev.value; pad_dirty = true; }
                if (ev.code == ABS_Y)  { inp->pad_state.ly = (int16_t)ev.value; pad_dirty = true; }
                if (ev.code == ABS_RX) { inp->pad_state.rx = (int16_t)ev.value; pad_dirty = true; }
                if (ev.code == ABS_RY) { inp->pad_state.ry = (int16_t)ev.value; pad_dirty = true; }
                if (ev.code == ABS_Z)  { inp->pad_state.lt = (uint8_t)ev.value; pad_dirty = true; }
                if (ev.code == ABS_RZ) { inp->pad_state.rt = (uint8_t)ev.value; pad_dirty = true; }
            }
        }
    }

    if (pad_dirty && inp->aoa_dev && inp->aoa_dev->gamepad_hid_registered) {
        aoa_hid_send_gamepad_report(inp->aoa_dev, &inp->pad_state);
    }
    return true;
}

#endif /* EXD_TARGET_DESKTOP */
