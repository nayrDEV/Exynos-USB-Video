#include "win_receiver.h"

#include <mmsystem.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static LARGE_INTEGER g_qpc_freq;

uint64_t exd_now_ns(void) {
    LARGE_INTEGER now;
    QueryPerformanceCounter(&now);
    return (uint64_t)((now.QuadPart * 1000000000ULL) / (uint64_t)g_qpc_freq.QuadPart);
}

typedef struct {
    HWND               hwnd;
    exd_win_config_t   cfg;
    libusb_context    *usb_ctx;
    exd_win_decoder_t *dec;
    exd_win_input_t   *inp;
    atomic_bool        quit;
    atomic_bool        session_disconnected;
    bool               is_fullscreen;
    WINDOWPLACEMENT    saved_wp;
    DWORD              saved_style;
} win_app_t;

static win_app_t *g_app = NULL;

static void post_title(HWND hwnd, const wchar_t *text) {
    wchar_t *dup = _wcsdup(text);
    if (dup) {
        if (!PostMessageW(hwnd, WM_EXD_UPDATE_TITLE, 0, (LPARAM)dup)) {
            free(dup);
        }
    }
}

static void toggle_fullscreen(win_app_t *app) {
    DWORD style = (DWORD)GetWindowLongPtrW(app->hwnd, GWL_STYLE);
    if (!app->is_fullscreen) {
        app->saved_style = style;
        app->saved_wp.length = sizeof(app->saved_wp);
        GetWindowPlacement(app->hwnd, &app->saved_wp);

        MONITORINFO mi;
        mi.cbSize = sizeof(mi);
        if (GetMonitorInfoW(MonitorFromWindow(app->hwnd, MONITOR_DEFAULTTOPRIMARY), &mi)) {
            SetWindowLongPtrW(app->hwnd, GWL_STYLE, (LONG_PTR)(style & ~WS_OVERLAPPEDWINDOW));
            SetWindowPos(app->hwnd, HWND_TOP,
                         mi.rcMonitor.left, mi.rcMonitor.top,
                         mi.rcMonitor.right - mi.rcMonitor.left,
                         mi.rcMonitor.bottom - mi.rcMonitor.top,
                         SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
            app->is_fullscreen = true;
        }
    } else {
        SetWindowLongPtrW(app->hwnd, GWL_STYLE, (LONG_PTR)(app->saved_style | WS_OVERLAPPEDWINDOW));
        SetWindowPlacement(app->hwnd, &app->saved_wp);
        SetWindowPos(app->hwnd, NULL, 0, 0, 0, 0,
                     SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
        app->is_fullscreen = false;
    }
}

static void on_usb_packet(const exd_packet_header_t *hdr,
                          const uint8_t *payload,
                          uint64_t host_rx_ns,
                          void *userdata) {
    win_app_t *app = (win_app_t *)userdata;
    if (!app || !app->dec) return;

    switch (hdr->type) {
        case EXD_PKT_VIDEO_CONFIG: {
            if (hdr->payload_len < sizeof(exd_video_config_t) || !payload) return;
            exd_video_config_t vcfg;
            memcpy(&vcfg, payload, sizeof(vcfg));
            const uint8_t *csd = (hdr->payload_len > sizeof(vcfg)) ? (payload + sizeof(vcfg)) : NULL;
            win_decoder_configure(app->dec, &vcfg, csd, hdr->payload_len - sizeof(vcfg));
            break;
        }
        case EXD_PKT_VIDEO_FRAME: {
            if (hdr->payload_len == 0 || !payload) return;
            win_decoder_submit_packet(app->dec, payload, hdr->payload_len,
                                      hdr->timestamp_ns, host_rx_ns, hdr->flags);
            break;
        }
        default:
            break;
    }
}

static void on_usb_disconnect(void *userdata) {
    win_app_t *app = (win_app_t *)userdata;
    if (app) atomic_store(&app->session_disconnected, true);
}

static DWORD WINAPI usb_session_thread(LPVOID arg) {
    win_app_t *app = (win_app_t *)arg;

    while (!atomic_load(&app->quit)) {
        exd_aoa_device_t aoa;
        memset(&aoa, 0, sizeof(aoa));

        post_title(app->hwnd,
                   L"Exynos Xclipse Mirror (Win7+) — Waiting for Samsung Galaxy A55 (USB AOA)...");

        int rc = aoa_open_or_switch(app->usb_ctx, app->cfg.aoa_description, app->cfg.verbose, &aoa);
        if (rc != 0) {
            if (!app->cfg.wait_for_device) {
                PostMessageW(app->hwnd, WM_CLOSE, 0, 0);
                break;
            }
            if (rc == LIBUSB_ERROR_NOT_SUPPORTED) {
                post_title(app->hwnd,
                           L"Exynos Xclipse Mirror — Bind WinUSB driver via Zadig (see README-WINDOWS.txt)");
            }
            for (int i = 0; i < 10 && !atomic_load(&app->quit); i++) {
                Sleep(50);
            }
            continue;
        }

        atomic_store(&app->session_disconnected, false);
        exd_usb_stream_t *stream = usb_stream_start(&aoa, on_usb_packet, on_usb_disconnect,
                                                    app, app->cfg.verbose);
        if (!stream) {
            aoa_close(&aoa);
            Sleep(500);
            continue;
        }

        win_input_bind_session(app->inp, &aoa, stream, app->dec);
        post_title(app->hwnd,
                   L"Exynos Xclipse Mirror — USB AOA Connected! Waiting for Galaxy A55 stream...");

        if (app->cfg.benchmark_on_start) {
            usb_stream_toggle_benchmark(stream, 1);
        }
        usb_stream_request_idr(stream);

        uint64_t last_hb_ns = exd_now_ns();
        while (!atomic_load(&app->quit) &&
               !atomic_load(&app->session_disconnected) &&
               usb_stream_is_alive(stream)) {
            uint64_t now = exd_now_ns();
            if (now - last_hb_ns >= 1000000000ULL) {
                last_hb_ns = now;
                usb_stream_send_packet(stream, EXD_PKT_HEARTBEAT, EXD_FLAG_NONE, &now, sizeof(now));
            }
            Sleep(25);
        }

        win_input_unbind_session(app->inp);
        usb_stream_stop(stream);
        aoa_close(&aoa);

        if (!app->cfg.wait_for_device) {
            PostMessageW(app->hwnd, WM_CLOSE, 0, 0);
            break;
        }
        Sleep(300);
    }
    return 0;
}

static LRESULT CALLBACK main_wnd_proc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    win_app_t *app = g_app;

    switch (msg) {
        case WM_EXD_FRAME_READY:
            if (app && app->dec) {
                win_decoder_present_latest(app->dec);
            }
            return 0;

        case WM_EXD_UPDATE_TITLE: {
            wchar_t *txt = (wchar_t *)lp;
            if (txt) {
                SetWindowTextW(hwnd, txt);
                free(txt);
            }
            return 0;
        }

        case WM_SIZE:
            if (app && app->dec && wp != SIZE_MINIMIZED) {
                win_decoder_on_resize(app->dec, LOWORD(lp), HIWORD(lp));
            }
            return 0;

        case WM_ERASEBKGND:
            return 1; /* Direct3D owns the entire client surface — prevents flicker */

        case WM_PAINT: {
            PAINTSTRUCT ps;
            HDC hdc = BeginPaint(hwnd, &ps);
            if (!app || !app->dec) {
                HBRUSH br = CreateSolidBrush(RGB(12, 14, 22));
                FillRect(hdc, &ps.rcPaint, br);
                DeleteObject(br);
            }
            EndPaint(hwnd, &ps);
            return 0;
        }

        case WM_DESTROY:
            if (app) atomic_store(&app->quit, true);
            PostQuitMessage(0);
            return 0;

        default:
            if (app && app->inp) {
                bool tog_fs = false, do_quit = false;
                if (win_input_handle_msg(app->inp, msg, wp, lp, &tog_fs, &do_quit)) {
                    if (tog_fs) toggle_fullscreen(app);
                    if (do_quit) DestroyWindow(hwnd);
                    return 0;
                }
            }
            return DefWindowProcW(hwnd, msg, wp, lp);
    }
}

static void show_help_dialog_or_stdout(void) {
    const char *help =
        "ExynosXclipseReceiver.exe — Ultra-Low-Latency USB 2.0 AOA Display Mirror (Windows 7+)\n\n"
        "Options:\n"
        "  -f, --fullscreen    Start borderless fullscreen\n"
        "  -n, --no-wait       Exit if no Samsung/AOA phone is connected\n"
        "  -s, --vsync         Enable VSync (default OFF for lowest latency)\n"
        "  -t, --touch-mouse   Inject clicks as touchscreen instead of mouse\n"
        "  -b, --benchmark     Enable glass-to-glass latency overlay on connect\n"
        "      --sw-decode     Force AVX2/SSE4 CPU HEVC decode\n"
        "      --d3d9          Force Direct3D 9Ex renderer (Win7 legacy GPUs)\n"
        "  -v, --verbose       Verbose console diagnostics\n\n"
        "Hotkeys:\n"
        "  F11 or RightCtrl+F  Toggle Fullscreen\n"
        "  RightCtrl+B         Toggle Latency Benchmark HUD on phone\n"
        "  RightCtrl+R         Request immediate HEVC IDR keyframe\n"
        "  RightCtrl+T         Toggle Mouse vs Touchscreen injection\n"
        "  RightCtrl+Q         Disconnect & Quit\n";
    if (AttachConsole(ATTACH_PARENT_PROCESS)) {
        FILE *fp = NULL;
        freopen_s(&fp, "CONOUT$", "w", stdout);
        fputs(help, stdout);
        fflush(stdout);
    } else {
        MessageBoxA(NULL, help, "Exynos Xclipse Display Receiver (Win7+)", MB_OK | MB_ICONINFORMATION);
    }
}

int WINAPI WinMain(HINSTANCE hInst, HINSTANCE hPrev, LPSTR lpCmdLine, int nCmdShow) {
    (void)hPrev;
    (void)lpCmdLine;

    QueryPerformanceFrequency(&g_qpc_freq);
    SetProcessDPIAware(); /* Built-in since Windows Vista / Windows 7 */
    timeBeginPeriod(1);   /* 1 ms Windows multimedia timer precision */

    exd_win_config_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.wait_for_device = true;
    cfg.aoa_description = AOA_STR_DESC_MIRROR;

    for (int i = 1; i < __argc; i++) {
        const char *a = __argv[i];
        if (strcmp(a, "-f") == 0 || strcmp(a, "--fullscreen") == 0) cfg.fullscreen = true;
        else if (strcmp(a, "-n") == 0 || strcmp(a, "--no-wait") == 0) cfg.wait_for_device = false;
        else if (strcmp(a, "-s") == 0 || strcmp(a, "--vsync") == 0) cfg.vsync = true;
        else if (strcmp(a, "-t") == 0 || strcmp(a, "--touch-mouse") == 0) cfg.touch_mouse = true;
        else if (strcmp(a, "-b") == 0 || strcmp(a, "--benchmark") == 0) cfg.benchmark_on_start = true;
        else if (strcmp(a, "--sw-decode") == 0) cfg.force_sw_decode = true;
        else if (strcmp(a, "--d3d9") == 0) cfg.force_d3d9 = true;
        else if (strcmp(a, "-v") == 0 || strcmp(a, "--verbose") == 0) cfg.verbose = true;
        else if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            show_help_dialog_or_stdout();
            timeEndPeriod(1);
            return 0;
        }
    }

    if (cfg.verbose && AttachConsole(ATTACH_PARENT_PROCESS)) {
        FILE *fp = NULL;
        freopen_s(&fp, "CONOUT$", "w", stderr);
    }

    win_app_t app;
    memset(&app, 0, sizeof(app));
    app.cfg = cfg;
    atomic_init(&app.quit, false);
    atomic_init(&app.session_disconnected, false);
    g_app = &app;

    if (libusb_init(&app.usb_ctx) != 0) {
        MessageBoxW(NULL, L"Failed to initialize libusb-1.0.", L"Exynos Xclipse Display", MB_ICONERROR);
        timeEndPeriod(1);
        return 1;
    }

    WNDCLASSEXW wc;
    memset(&wc, 0, sizeof(wc));
    wc.cbSize = sizeof(wc);
    wc.style = CS_HREDRAW | CS_VREDRAW;
    wc.lpfnWndProc = main_wnd_proc;
    wc.hInstance = hInst;
    wc.hIcon = LoadIconW(hInst, MAKEINTRESOURCEW(1));
    wc.hCursor = LoadCursorW(NULL, MAKEINTRESOURCEW(32512)); /* IDC_ARROW */
    wc.hbrBackground = (HBRUSH)GetStockObject(BLACK_BRUSH);
    wc.lpszClassName = L"ExynosXclipseMirrorWnd";
    RegisterClassExW(&wc);

    RECT wr = { 0, 0, 1280, 720 };
    AdjustWindowRect(&wr, WS_OVERLAPPEDWINDOW, FALSE);

    app.hwnd = CreateWindowExW(
        0, wc.lpszClassName,
        L"Exynos Xclipse Mirror (Win7+) — Waiting for Samsung Galaxy A55 (USB AOA)...",
        WS_OVERLAPPEDWINDOW,
        CW_USEDEFAULT, CW_USEDEFAULT,
        wr.right - wr.left, wr.bottom - wr.top,
        NULL, NULL, hInst, NULL
    );
    if (!app.hwnd) {
        libusb_exit(app.usb_ctx);
        timeEndPeriod(1);
        return 1;
    }

    ShowWindow(app.hwnd, nCmdShow);
    UpdateWindow(app.hwnd);

    app.dec = win_decoder_create(app.hwnd, &cfg);
    if (!app.dec) {
        MessageBoxW(app.hwnd,
                    L"Failed to initialize Direct3D 11 / Direct3D 9Ex graphics adapter.",
                    L"Exynos Xclipse Display", MB_ICONERROR);
        DestroyWindow(app.hwnd);
        libusb_exit(app.usb_ctx);
        timeEndPeriod(1);
        return 1;
    }

    app.inp = win_input_create(app.hwnd, &cfg);
    if (cfg.fullscreen) {
        toggle_fullscreen(&app);
    }

    HANDLE usb_thr = CreateThread(NULL, 0, usb_session_thread, &app, 0, NULL);

    MSG msg;
    while (GetMessageW(&msg, NULL, 0, 0) > 0) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }

    atomic_store(&app.quit, true);
    if (usb_thr) {
        WaitForSingleObject(usb_thr, 3000);
        CloseHandle(usb_thr);
    }

    win_input_destroy(app.inp);
    win_decoder_destroy(app.dec);
    libusb_exit(app.usb_ctx);
    timeEndPeriod(1);
    return 0;
}
