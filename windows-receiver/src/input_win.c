#include "win_receiver.h"

#include <math.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <windowsx.h>
#include <xinput.h>

typedef DWORD (WINAPI *PFN_XInputGetState)(DWORD, XINPUT_STATE *);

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
    AKEY_DEL          = 67,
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

struct exd_win_input {
    HWND               hwnd;
    exd_win_config_t   cfg;
    CRITICAL_SECTION   cs;
    exd_aoa_device_t  *aoa_dev;
    exd_usb_stream_t  *stream;
    exd_win_decoder_t *dec;

    bool               touch_mouse;
    uint8_t            mouse_buttons;

    /* XInput dynamic loader (xinput1_4.dll -> Win7 built-in xinput9_1_0.dll) */
    HMODULE            mod_xinput;
    PFN_XInputGetState fn_xinput_get_state;
    HANDLE             pad_thread;
    atomic_bool        pad_running;
    bool               pad_connected;
    exd_aoa_gamepad_report_t pad_state;
};

static uint32_t vk_to_android(WPARAM vk, LPARAM lp) {
    bool ext = (lp & (1 << 24)) != 0;
    if (vk >= 'A' && vk <= 'Z') return (uint32_t)(AKEY_A + (vk - 'A'));
    if (vk >= '1' && vk <= '9') return (uint32_t)(AKEY_0 + 1 + (vk - '1'));
    if (vk == '0') return AKEY_0;
    if (vk >= VK_F1 && vk <= VK_F12) return (uint32_t)(AKEY_F1 + (vk - VK_F1));

    switch (vk) {
        case VK_RETURN:     return AKEY_ENTER;
        case VK_ESCAPE:     return AKEY_ESCAPE;
        case VK_BACK:       return AKEY_DEL;
        case VK_TAB:        return AKEY_TAB;
        case VK_SPACE:      return AKEY_SPACE;
        case VK_OEM_MINUS:  return AKEY_MINUS;
        case VK_OEM_PLUS:   return AKEY_EQUALS;
        case VK_OEM_4:      return AKEY_LEFT_BRACKET;
        case VK_OEM_6:      return AKEY_RIGHT_BRACKET;
        case VK_OEM_5:      return AKEY_BACKSLASH;
        case VK_OEM_1:      return AKEY_SEMICOLON;
        case VK_OEM_7:      return AKEY_APOSTROPHE;
        case VK_OEM_3:      return AKEY_GRAVE;
        case VK_OEM_COMMA:  return AKEY_COMMA;
        case VK_OEM_PERIOD: return AKEY_PERIOD;
        case VK_OEM_2:      return AKEY_SLASH;
        case VK_CAPITAL:    return AKEY_CAPS_LOCK;
        case VK_INSERT:     return AKEY_INSERT;
        case VK_HOME:       return AKEY_MOVE_HOME;
        case VK_PRIOR:      return AKEY_PAGE_UP;
        case VK_DELETE:     return AKEY_FORWARD_DEL;
        case VK_END:        return AKEY_MOVE_END;
        case VK_NEXT:       return AKEY_PAGE_DOWN;
        case VK_UP:         return AKEY_DPAD_UP;
        case VK_DOWN:       return AKEY_DPAD_DOWN;
        case VK_LEFT:       return AKEY_DPAD_LEFT;
        case VK_RIGHT:      return AKEY_DPAD_RIGHT;
        case VK_CONTROL:    return ext ? AKEY_CTRL_RIGHT : AKEY_CTRL_LEFT;
        case VK_LCONTROL:   return AKEY_CTRL_LEFT;
        case VK_RCONTROL:   return AKEY_CTRL_RIGHT;
        case VK_SHIFT:      return (MapVirtualKeyW((UINT)((lp >> 16) & 0xFF), MAPVK_VSC_TO_VK_EX) == VK_RSHIFT)
                                   ? AKEY_SHIFT_RIGHT : AKEY_SHIFT_LEFT;
        case VK_MENU:       return ext ? AKEY_ALT_RIGHT : AKEY_ALT_LEFT;
        case VK_LWIN:       return AKEY_META_LEFT;
        case VK_RWIN:       return AKEY_META_RIGHT;
        case VK_BROWSER_BACK: return AKEY_BACK;
        case VK_BROWSER_HOME: return AKEY_HOME;
        default:            return AKEY_UNKNOWN;
    }
}

static uint32_t current_android_metastate(void) {
    uint32_t m = 0;
    if (GetKeyState(VK_LSHIFT) & 0x8000)   m |= 0x01u | 0x40u;
    if (GetKeyState(VK_RSHIFT) & 0x8000)   m |= 0x01u | 0x80u;
    if (GetKeyState(VK_LCONTROL) & 0x8000) m |= 0x1000u | 0x2000u;
    if (GetKeyState(VK_RCONTROL) & 0x8000) m |= 0x1000u | 0x4000u;
    if (GetKeyState(VK_LMENU) & 0x8000)    m |= 0x02u | 0x10u;
    if (GetKeyState(VK_RMENU) & 0x8000)    m |= 0x02u | 0x20u;
    return m;
}

static bool map_client_to_norm(exd_win_input_t *inp, int cx, int cy, int32_t *nx, int32_t *ny) {
    if (!inp->dec) return false;
    exd_viewport_t vp;
    win_decoder_get_viewport(inp->dec, &vp);
    if (vp.video_w <= 0 || vp.video_h <= 0) return false;
    double rx = (double)(cx - vp.video_x) / (double)vp.video_w;
    double ry = (double)(cy - vp.video_y) / (double)vp.video_h;
    if (rx < 0.0) rx = 0.0;
    if (rx > 1.0) rx = 1.0;
    if (ry < 0.0) ry = 0.0;
    if (ry > 1.0) ry = 1.0;
    *nx = (int32_t)llround(rx * 65535.0);
    *ny = (int32_t)llround(ry * 65535.0);
    return true;
}

static void send_mouse(exd_win_input_t *inp, uint8_t action, int cx, int cy, int32_t vs, int32_t hs) {
    EnterCriticalSection(&inp->cs);
    exd_usb_stream_t *stream = inp->stream;
    LeaveCriticalSection(&inp->cs);
    if (!stream) return;

    int32_t nx = 0, ny = 0;
    if (!map_client_to_norm(inp, cx, cy, &nx, &ny)) return;

    exd_hid_mouse_t pkt;
    pkt.action  = action;
    pkt.buttons = inp->mouse_buttons;
    pkt.flags   = (uint16_t)(EXD_MOUSE_FLAG_ABS | (inp->touch_mouse ? EXD_MOUSE_FLAG_TOUCH : 0u));
    pkt.x       = nx;
    pkt.y       = ny;
    pkt.vscroll = vs;
    pkt.hscroll = hs;
    usb_stream_send_packet(stream, EXD_PKT_HID_MOUSE, EXD_FLAG_NONE, &pkt, sizeof(pkt));
}

static uint8_t xinput_dpad_to_hat(WORD w) {
    bool u = (w & XINPUT_GAMEPAD_DPAD_UP) != 0;
    bool d = (w & XINPUT_GAMEPAD_DPAD_DOWN) != 0;
    bool l = (w & XINPUT_GAMEPAD_DPAD_LEFT) != 0;
    bool r = (w & XINPUT_GAMEPAD_DPAD_RIGHT) != 0;
    if (u && r) return 1;
    if (d && r) return 3;
    if (d && l) return 5;
    if (u && l) return 7;
    if (u)      return 0;
    if (r)      return 2;
    if (d)      return 4;
    if (l)      return 6;
    return 8;
}

static DWORD WINAPI xinput_poll_thread(LPVOID arg) {
    exd_win_input_t *inp = (exd_win_input_t *)arg;
    while (atomic_load(&inp->pad_running)) {
        XINPUT_STATE st;
        memset(&st, 0, sizeof(st));
        bool connected = (inp->fn_xinput_get_state && inp->fn_xinput_get_state(0, &st) == ERROR_SUCCESS);

        EnterCriticalSection(&inp->cs);
        exd_aoa_device_t *dev = inp->aoa_dev;
        if (connected && dev) {
            if (!dev->gamepad_hid_registered) {
                aoa_hid_register_gamepad(dev, AOA_HID_ID_GAMEPAD_BASE);
            }
            exd_aoa_gamepad_report_t r;
            memset(&r, 0, sizeof(r));
            WORD w = st.Gamepad.wButtons;
            uint16_t b = 0;
            if (w & XINPUT_GAMEPAD_A)              b |= (1u << 0);
            if (w & XINPUT_GAMEPAD_B)              b |= (1u << 1);
            if (w & XINPUT_GAMEPAD_X)              b |= (1u << 3);
            if (w & XINPUT_GAMEPAD_Y)              b |= (1u << 4);
            if (w & XINPUT_GAMEPAD_LEFT_SHOULDER)  b |= (1u << 6);
            if (w & XINPUT_GAMEPAD_RIGHT_SHOULDER) b |= (1u << 7);
            if (w & XINPUT_GAMEPAD_BACK)           b |= (1u << 10);
            if (w & XINPUT_GAMEPAD_START)          b |= (1u << 11);
            if (w & XINPUT_GAMEPAD_LEFT_THUMB)     b |= (1u << 13);
            if (w & XINPUT_GAMEPAD_RIGHT_THUMB)    b |= (1u << 14);
            r.buttons = b;
            r.hat = xinput_dpad_to_hat(w);
            r.lx = st.Gamepad.sThumbLX;
            /* Invert Y axis: XInput +Y is up, HID/Android +Y is down */
            r.ly = (st.Gamepad.sThumbLY == -32768) ? 32767 : (int16_t)(-st.Gamepad.sThumbLY);
            r.rx = st.Gamepad.sThumbRX;
            r.ry = (st.Gamepad.sThumbRY == -32768) ? 32767 : (int16_t)(-st.Gamepad.sThumbRY);
            r.lt = st.Gamepad.bLeftTrigger;
            r.rt = st.Gamepad.bRightTrigger;

            if (!inp->pad_connected || memcmp(&r, &inp->pad_state, sizeof(r)) != 0) {
                inp->pad_connected = true;
                inp->pad_state = r;
                aoa_hid_send_gamepad_report(dev, &r);
            }
        } else if (!connected && inp->pad_connected) {
            inp->pad_connected = false;
            if (dev && dev->gamepad_hid_registered) {
                aoa_hid_unregister_gamepad(dev);
            }
        }
        LeaveCriticalSection(&inp->cs);

        Sleep(connected ? 4 : 250); /* 250 Hz active polling, 4 Hz idle detection */
    }
    return 0;
}

exd_win_input_t *win_input_create(HWND hwnd, const exd_win_config_t *cfg) {
    exd_win_input_t *inp = (exd_win_input_t *)calloc(1, sizeof(*inp));
    if (!inp) return NULL;
    inp->hwnd = hwnd;
    if (cfg) {
        inp->cfg = *cfg;
        inp->touch_mouse = cfg->touch_mouse;
    }
    inp->pad_state.hat = 8;
    InitializeCriticalSection(&inp->cs);

    /* Load XInput dynamically: Win8/10/11 -> Win7 built-in xinput9_1_0.dll */
    inp->mod_xinput = LoadLibraryW(L"xinput1_4.dll");
    if (!inp->mod_xinput) inp->mod_xinput = LoadLibraryW(L"xinput9_1_0.dll");
    if (inp->mod_xinput) {
        inp->fn_xinput_get_state =
            (PFN_XInputGetState)(void *)GetProcAddress(inp->mod_xinput, "XInputGetState");
    }

    if (inp->fn_xinput_get_state) {
        atomic_init(&inp->pad_running, true);
        inp->pad_thread = CreateThread(NULL, 0, xinput_poll_thread, inp, 0, NULL);
    }
    return inp;
}

void win_input_destroy(exd_win_input_t *inp) {
    if (!inp) return;
    atomic_store(&inp->pad_running, false);
    if (inp->pad_thread) {
        WaitForSingleObject(inp->pad_thread, 1000);
        CloseHandle(inp->pad_thread);
    }
    win_input_unbind_session(inp);
    if (inp->mod_xinput) FreeLibrary(inp->mod_xinput);
    DeleteCriticalSection(&inp->cs);
    free(inp);
}

void win_input_bind_session(exd_win_input_t *inp,
                            exd_aoa_device_t *aoa_dev,
                            exd_usb_stream_t *stream,
                            exd_win_decoder_t *dec) {
    if (!inp) return;
    EnterCriticalSection(&inp->cs);
    inp->aoa_dev = aoa_dev;
    inp->stream = stream;
    inp->dec = dec;
    LeaveCriticalSection(&inp->cs);
}

void win_input_unbind_session(exd_win_input_t *inp) {
    if (!inp) return;
    EnterCriticalSection(&inp->cs);
    if (inp->aoa_dev && inp->aoa_dev->gamepad_hid_registered) {
        aoa_hid_unregister_gamepad(inp->aoa_dev);
    }
    inp->aoa_dev = NULL;
    inp->stream = NULL;
    inp->pad_connected = false;
    LeaveCriticalSection(&inp->cs);
}

bool win_input_handle_msg(exd_win_input_t *inp,
                          UINT msg,
                          WPARAM wp,
                          LPARAM lp,
                          bool *out_toggle_fullscreen,
                          bool *out_quit) {
    if (!inp) return false;
    if (out_toggle_fullscreen) *out_toggle_fullscreen = false;
    if (out_quit) *out_quit = false;

    switch (msg) {
        case WM_KEYDOWN:
        case WM_SYSKEYDOWN:
        case WM_KEYUP:
        case WM_SYSKEYUP: {
            bool down = (msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN);
            bool repeat = down && ((lp & (1 << 30)) != 0);
            bool rctrl = (GetKeyState(VK_RCONTROL) & 0x8000) != 0;

            if (down && !repeat) {
                if (wp == VK_F11 || (rctrl && wp == 'F')) {
                    if (out_toggle_fullscreen) *out_toggle_fullscreen = true;
                    return true;
                }
                if (rctrl && wp == 'B') {
                    EnterCriticalSection(&inp->cs);
                    if (inp->stream) usb_stream_toggle_benchmark(inp->stream, 2);
                    LeaveCriticalSection(&inp->cs);
                    return true;
                }
                if (rctrl && wp == 'R') {
                    EnterCriticalSection(&inp->cs);
                    if (inp->stream) usb_stream_request_idr(inp->stream);
                    LeaveCriticalSection(&inp->cs);
                    return true;
                }
                if (rctrl && wp == 'T') {
                    inp->touch_mouse = !inp->touch_mouse;
                    return true;
                }
                if (rctrl && wp == 'Q') {
                    if (out_quit) *out_quit = true;
                    return true;
                }
            }

            uint32_t akey = vk_to_android(wp, lp);
            if (akey != AKEY_UNKNOWN) {
                EnterCriticalSection(&inp->cs);
                exd_usb_stream_t *stream = inp->stream;
                LeaveCriticalSection(&inp->cs);
                if (stream) {
                    exd_hid_key_t kp;
                    kp.action = down ? EXD_KEY_DOWN : EXD_KEY_UP;
                    kp.repeat = repeat ? 1u : 0u;
                    kp.reserved = 0;
                    kp.android_keycode = akey;
                    kp.metastate = current_android_metastate();
                    usb_stream_send_packet(stream, EXD_PKT_HID_KEY, EXD_FLAG_NONE, &kp, sizeof(kp));
                }
                return true;
            }
            return false;
        }

        case WM_MOUSEMOVE: {
            int x = GET_X_LPARAM(lp), y = GET_Y_LPARAM(lp);
            uint8_t act = (inp->mouse_buttons != 0) ? EXD_MOUSE_MOVE : EXD_MOUSE_HOVER;
            if (!inp->touch_mouse || inp->mouse_buttons != 0) {
                send_mouse(inp, act, x, y, 0, 0);
            }
            return true;
        }

        case WM_LBUTTONDOWN:
        case WM_RBUTTONDOWN:
        case WM_MBUTTONDOWN:
        case WM_XBUTTONDOWN: {
            SetCapture(inp->hwnd);
            uint8_t m = (msg == WM_LBUTTONDOWN) ? EXD_MOUSE_BTN_LEFT :
                        (msg == WM_RBUTTONDOWN) ? EXD_MOUSE_BTN_RIGHT :
                        (msg == WM_MBUTTONDOWN) ? EXD_MOUSE_BTN_MIDDLE :
                        (GET_XBUTTON_WPARAM(wp) == XBUTTON1 ? EXD_MOUSE_BTN_BACK : EXD_MOUSE_BTN_FORWARD);
            inp->mouse_buttons |= m;
            send_mouse(inp, EXD_MOUSE_DOWN, GET_X_LPARAM(lp), GET_Y_LPARAM(lp), 0, 0);
            return true;
        }

        case WM_LBUTTONUP:
        case WM_RBUTTONUP:
        case WM_MBUTTONUP:
        case WM_XBUTTONUP: {
            uint8_t m = (msg == WM_LBUTTONUP) ? EXD_MOUSE_BTN_LEFT :
                        (msg == WM_RBUTTONUP) ? EXD_MOUSE_BTN_RIGHT :
                        (msg == WM_MBUTTONUP) ? EXD_MOUSE_BTN_MIDDLE :
                        (GET_XBUTTON_WPARAM(wp) == XBUTTON1 ? EXD_MOUSE_BTN_BACK : EXD_MOUSE_BTN_FORWARD);
            inp->mouse_buttons &= (uint8_t)~m;
            if (inp->mouse_buttons == 0) ReleaseCapture();
            send_mouse(inp, EXD_MOUSE_UP, GET_X_LPARAM(lp), GET_Y_LPARAM(lp), 0, 0);
            return true;
        }

        case WM_MOUSEWHEEL:
        case WM_MOUSEHWHEEL: {
            POINT pt = { GET_X_LPARAM(lp), GET_Y_LPARAM(lp) };
            ScreenToClient(inp->hwnd, &pt);
            int32_t delta = (int32_t)GET_WHEEL_DELTA_WPARAM(wp);
            if (msg == WM_MOUSEWHEEL) send_mouse(inp, EXD_MOUSE_SCROLL, pt.x, pt.y, delta, 0);
            else                      send_mouse(inp, EXD_MOUSE_SCROLL, pt.x, pt.y, 0, delta);
            return true;
        }

        default:
            return false;
    }
}
