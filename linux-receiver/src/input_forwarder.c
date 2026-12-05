#define _POSIX_C_SOURCE 200809L

#include "receiver.h"
#include "android_input.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <SDL2/SDL.h>

struct exd_input {
    exd_config_t      cfg;
    exd_aoa_device_t *aoa_dev;
    exd_usb_stream_t *stream;
    exd_decoder_t    *dec;

    bool              touch_mouse;
    uint8_t           mouse_buttons;
    bool              has_deferred_motion;
    uint8_t           deferred_act;
    int               deferred_x;
    int               deferred_y;
    uint64_t          last_motion_tx_ns;

    /* Active SDL GameController -> AOA 2.0 native kernel HID Gamepad */
    SDL_GameController       *pad;
    SDL_JoystickID            pad_instance_id;
    exd_aoa_gamepad_report_t  pad_state;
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

static void send_mouse_pkt(exd_input_t *inp,
                           uint8_t action,
                           int wx,
                           int wy,
                           int32_t vscroll,
                           int32_t hscroll) {
    if (!inp->stream || !inp->dec) return;
    exd_viewport_t vp;
    decoder_get_viewport(inp->dec, &vp);
    int32_t nx = 0, ny = 0;
    if (!exd_map_viewport_norm(&vp, wx, wy, &nx, &ny)) {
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

    r.hat = exd_dpad_to_hat(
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
    inp->has_deferred_motion = false;
    inp->last_motion_tx_ns = 0;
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
                    /* Coalesce high-polling-rate (1000 Hz) motion into latest position */
                    inp->has_deferred_motion = true;
                    inp->deferred_act = act;
                    inp->deferred_x = ev.motion.x;
                    inp->deferred_y = ev.motion.y;
                }
                break;
            }

            case SDL_MOUSEBUTTONDOWN:
            case SDL_MOUSEBUTTONUP: {
                inp->has_deferred_motion = false;
                inp->last_motion_tx_ns = 0;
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
                inp->has_deferred_motion = false;
                inp->last_motion_tx_ns = 0;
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

    /* Rate-limit coalesced hover/drag packets to <=500 Hz (2 ms) for ultra-snappy gaming aim
     * while preventing 1000-8000 Hz gaming mice from saturating half-duplex USB 2.0 Bulk OUT. */
    if (inp->has_deferred_motion && inp->stream) {
        uint64_t now = exd_now_ns();
        if (now - inp->last_motion_tx_ns >= 2000000ULL) {
            send_mouse_pkt(inp, inp->deferred_act, inp->deferred_x, inp->deferred_y, 0, 0);
            inp->last_motion_tx_ns = now;
            inp->has_deferred_motion = false;
        }
    }

    if (pad_event) {
        refresh_and_send_gamepad(inp);
    }
    return true;
}
