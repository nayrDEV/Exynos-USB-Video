#include "win_receiver.h"

#include <mmsystem.h>
#include <shellapi.h>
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

typedef enum {
    UI_STATE_WAITING = 0,
    UI_STATE_BAD_DRIVER = 1,
    UI_STATE_CONNECTED_WAIT_STREAM = 2,
} ui_banner_state_t;

typedef struct {
    HWND               hwnd;
    exd_win_config_t   cfg;
    libusb_context    *usb_ctx;
    exd_win_decoder_t *dec;
    exd_win_audio_t   *aud;
    exd_win_input_t   *inp;
    atomic_bool        quit;
    atomic_bool        session_disconnected;
    bool               is_fullscreen;
    WINDOWPLACEMENT    saved_wp;
    DWORD              saved_style;

    CRITICAL_SECTION   ui_cs;
    ui_banner_state_t  ui_state;
    exd_win_usb_diag_t last_diag;
    uint32_t           popup_shown_vidpid;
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

static void update_ui_status(win_app_t *app, ui_banner_state_t st, const exd_win_usb_diag_t *diag) {
    EnterCriticalSection(&app->ui_cs);
    bool changed = (app->ui_state != st);
    if (diag) {
        if (app->last_diag.state != diag->state ||
            app->last_diag.vid != diag->vid ||
            app->last_diag.pid != diag->pid ||
            wcscmp(app->last_diag.driver_name, diag->driver_name) != 0) {
            changed = true;
        }
        app->last_diag = *diag;
    } else if (st == UI_STATE_WAITING) {
        memset(&app->last_diag, 0, sizeof(app->last_diag));
    }
    app->ui_state = st;
    LeaveCriticalSection(&app->ui_cs);

    if (changed) {
        PostMessageW(app->hwnd, WM_EXD_UPDATE_STATUS, 0, 0);
    }
}

static void maybe_show_driver_popup(win_app_t *app, const exd_win_usb_diag_t *diag) {
    if (!app || !diag || app->cfg.no_driver_popup) return;
    if (diag->state != WIN_USB_DIAG_SAMSUNG_BAD_DRIVER &&
        diag->state != WIN_USB_DIAG_AOA_BAD_DRIVER) {
        return;
    }

    uint32_t key = ((uint32_t)diag->vid << 16) | (uint32_t)diag->pid | ((uint32_t)diag->state << 28);
    if (app->popup_shown_vidpid == key) return;
    app->popup_shown_vidpid = key;

    wchar_t msg[1024];
    const wchar_t *phase = (diag->state == WIN_USB_DIAG_AOA_BAD_DRIVER)
        ? L"O celular entrou em modo Android Accessory (AOA), mas falta o driver WinUSB na interface de acessorio!"
        : L"Celular Samsung detectado, mas o Windows esta usando o driver MTP/Samsung em vez de WinUSB!";

    swprintf(msg, 1024,
             L"%ls\n\n"
             L"Dispositivo detectado: %ls\n"
             L"USB ID: VID_%04X & PID_%04X\n"
             L"Driver atual no Windows: %ls\n"
             L"Driver necessario: WinUSB (ou libusbK)\n\n"
             L"Como corrigir em 30 segundos com o Zadig:\n"
             L"  1. Abra o Zadig (https://zadig.akeo.ie/)\n"
             L"  2. No menu superior: Options -> List All Devices\n"
             L"  3. Selecione \"%ls\" (%04X:%04X)\n"
             L"  4. Escolha WinUSB a direita e clique em Replace/Install Driver\n"
             L"  5. Se aparecer 18D1:2D00 ou 18D1:2D01 depois, faca 1x nele tambem\n\n"
             L"Deseja abrir o site oficial do Zadig agora?",
             phase,
             diag->device_name[0] ? diag->device_name : L"Samsung / Android USB",
             diag->vid, diag->pid,
             diag->driver_name[0] ? diag->driver_name : L"(Nenhum)",
             diag->device_name[0] ? diag->device_name : L"Android / Samsung",
             diag->vid, diag->pid);

    int res = MessageBoxW(app->hwnd, msg,
                          L"Exynos USB Video — Driver WinUSB Necessario (Zadig)",
                          MB_YESNO | MB_ICONWARNING | MB_SETFOREGROUND);
    if (res == IDYES) {
        ShellExecuteW(NULL, L"open", L"https://zadig.akeo.ie/", NULL, NULL, SW_SHOWNORMAL);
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

static void paint_status_dashboard(HWND hwnd, HDC hdc, const RECT *client, win_app_t *app) {
    (void)hwnd;
    ui_banner_state_t st = UI_STATE_WAITING;
    exd_win_usb_diag_t diag;
    memset(&diag, 0, sizeof(diag));
    exd_stats_t dstats;
    memset(&dstats, 0, sizeof(dstats));

    if (app) {
        EnterCriticalSection(&app->ui_cs);
        st = app->ui_state;
        diag = app->last_diag;
        LeaveCriticalSection(&app->ui_cs);
        if (app->dec) win_decoder_get_stats(app->dec, &dstats);
    }

    int w = client->right - client->left;
    int h = client->bottom - client->top;
    if (w <= 0 || h <= 0) return;

    HBRUSH bg = CreateSolidBrush(RGB(15, 23, 42));
    FillRect(hdc, client, bg);
    DeleteObject(bg);

    SetBkMode(hdc, TRANSPARENT);

    HFONT f_title = CreateFontW(30, 0, 0, 0, FW_BOLD, FALSE, FALSE, FALSE,
                                DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                                CLEARTYPE_QUALITY, FF_SWISS, L"Segoe UI");
    HFONT f_sub   = CreateFontW(18, 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE,
                                DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                                CLEARTYPE_QUALITY, FF_SWISS, L"Segoe UI");
    HFONT f_body  = CreateFontW(16, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                                DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                                CLEARTYPE_QUALITY, FF_SWISS, L"Segoe UI");
    HFONT f_mono  = CreateFontW(15, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                                DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                                CLEARTYPE_QUALITY, FF_MODERN, L"Consolas");

    int pad_x = 48;
    int y = 38;

    HFONT old_f = (HFONT)SelectObject(hdc, f_title);
    SetTextColor(hdc, RGB(248, 250, 252));
    RECT r_title = { pad_x, y, w - pad_x, y + 40 };
    DrawTextW(hdc, L"Exynos USB Video v0.2.0 — Windows Receiver", -1, &r_title, DT_LEFT | DT_SINGLELINE);
    y += 42;

    SelectObject(hdc, f_body);
    SetTextColor(hdc, RGB(56, 189, 248));
    RECT r_sub = { pad_x, y, w - pad_x, y + 26 };
    DrawTextW(hdc, L"USB 2.0 AOA  •  HEVC Ultra-Low Latency  •  48 kHz Studio Lossless LPCM Audio  •  Win7–Win11",
              -1, &r_sub, DT_LEFT | DT_SINGLELINE);
    y += 42;

    /* Status card */
    int card_h = (st == UI_STATE_BAD_DRIVER) ? 330 : 210;
    RECT card = { pad_x, y, w - pad_x, y + card_h };
    COLORREF card_bg = (st == UI_STATE_BAD_DRIVER) ? RGB(45, 24, 24)
                     : (st == UI_STATE_CONNECTED_WAIT_STREAM) ? RGB(17, 42, 38)
                     : RGB(30, 41, 59);
    COLORREF border_col = (st == UI_STATE_BAD_DRIVER) ? RGB(245, 158, 11)
                        : (st == UI_STATE_CONNECTED_WAIT_STREAM) ? RGB(16, 185, 129)
                        : RGB(51, 65, 85);

    HBRUSH cbr = CreateSolidBrush(card_bg);
    HPEN cpen = CreatePen(PS_SOLID, 2, border_col);
    HGDIOBJ old_br = SelectObject(hdc, cbr);
    HGDIOBJ old_pen = SelectObject(hdc, cpen);
    RoundRect(hdc, card.left, card.top, card.right, card.bottom, 16, 16);
    SelectObject(hdc, old_br);
    SelectObject(hdc, old_pen);
    DeleteObject(cbr);
    DeleteObject(cpen);

    RECT inner = { card.left + 24, card.top + 20, card.right - 24, card.bottom - 18 };
    SelectObject(hdc, f_sub);

    if (st == UI_STATE_BAD_DRIVER) {
        SetTextColor(hdc, RGB(251, 191, 36));
        const wchar_t *hdr_txt = (diag.state == WIN_USB_DIAG_AOA_BAD_DRIVER)
            ? L"ATENCAO: Driver WinUSB faltando no modo Android Accessory (AOA)!"
            : L"ATENCAO: Driver WinUSB faltando no aparelho Samsung (use o Zadig)!";
        DrawTextW(hdc, hdr_txt, -1, &inner, DT_LEFT | DT_SINGLELINE);
        inner.top += 34;

        SelectObject(hdc, f_mono);
        SetTextColor(hdc, RGB(254, 226, 226));
        wchar_t info[512];
        swprintf(info, 512,
                 L"Dispositivo : %ls\n"
                 L"USB ID      : VID_%04X  PID_%04X\n"
                 L"Driver atual: %ls   -->   Necessario: WinUSB (ou libusbK)",
                 diag.device_name[0] ? diag.device_name : L"Samsung / Android USB",
                 diag.vid, diag.pid,
                 diag.driver_name[0] ? diag.driver_name : L"(Nenhum driver)");
        DrawTextW(hdc, info, -1, &inner, DT_LEFT | DT_WORDBREAK);
        inner.top += 74;

        SelectObject(hdc, f_body);
        SetTextColor(hdc, RGB(226, 232, 240));
        const wchar_t *steps =
            L"Passo a passo rapido (uma unica vez neste PC):\n"
            L"  1. Pressione [Z] para abrir o Zadig (https://zadig.akeo.ie/) e execute-o.\n"
            L"  2. No menu do Zadig clique em: Options -> List All Devices.\n"
            L"  3. Selecione o dispositivo listado acima na caixa suspensa.\n"
            L"  4. Escolha \"WinUSB\" a direita da seta verde e clique em Replace / Install Driver.\n"
            L"  5. Se o celular alternar para 18D1:2D00 ou 18D1:2D01 sem imagem, repita 1x nele tambem.\n"
            L"     (A janela detecta e conecta automaticamente assim que o WinUSB terminar!)";
        DrawTextW(hdc, steps, -1, &inner, DT_LEFT | DT_WORDBREAK);
    } else if (st == UI_STATE_CONNECTED_WAIT_STREAM) {
        SetTextColor(hdc, RGB(52, 211, 153));
        DrawTextW(hdc, L"USB AOA Conectado! Aguardando video + audio do Samsung Galaxy...",
                  -1, &inner, DT_LEFT | DT_SINGLELINE);
        inner.top += 36;

        SelectObject(hdc, f_body);
        SetTextColor(hdc, RGB(226, 232, 240));
        const wchar_t *hint =
            L"Se a imagem nao aparecer em 3 segundos, verifique no celular:\n"
            L"  • Toque em OK na permissao de acessorio USB (marque \"Sempre abrir\").\n"
            L"  • Confirme se o Shizuku esta rodando (preferencialmente via Depuracao sem Fio).\n"
            L"  • Abra o app Exynos USB Video e toque em \"Connect Attached USB AOA Receiver\".";
        DrawTextW(hdc, hint, -1, &inner, DT_LEFT | DT_WORDBREAK);
    } else {
        SetTextColor(hdc, RGB(148, 163, 184));
        DrawTextW(hdc, L"Aguardando conectar smartphone Samsung Galaxy (Exynos Xclipse) via USB...",
                  -1, &inner, DT_LEFT | DT_SINGLELINE);
        inner.top += 36;

        SelectObject(hdc, f_body);
        SetTextColor(hdc, RGB(203, 213, 225));
        const wchar_t *wait_txt =
            L"• Plugue um cabo USB-C de dados (USB 2.0 ou superior) no PC.\n"
            L"• A verificacao automatica de driver WinUSB/Zadig roda em tempo real.\n"
            L"• Ao conectar, video (ate 120 Hz) e audio (48 kHz Lossless) iniciam automaticamente.\n"
            L"• Controles Xbox / XInput conectados no PC sao enviados direto ao Android via HID.";
        DrawTextW(hdc, wait_txt, -1, &inner, DT_LEFT | DT_WORDBREAK);
    }

    /* Footer hardware & shortcut bar */
    int fy = card.bottom + 24;
    if (fy + 48 < h) {
        SelectObject(hdc, f_mono);
        SetTextColor(hdc, RGB(148, 163, 184));
        wchar_t foot[256];
        swprintf(foot, 256,
                 L"Render/Decode: %hs   |   Audio: WinMM 48kHz Studio Lossless (Win7+)\n"
                 L"Atalhos: [Z] Baixar Zadig   [D] Gerenciador de Dispositivos   [F11] Tela Cheia   [RightCtrl+Q] Sair",
                 dstats.backend_name[0] ? dstats.backend_name : "Auto (D3D11/D3D9Ex/GDI)");
        RECT r_foot = { pad_x, fy, w - pad_x, h - 16 };
        DrawTextW(hdc, foot, -1, &r_foot, DT_LEFT | DT_WORDBREAK);
    }

    SelectObject(hdc, old_f);
    DeleteObject(f_title);
    DeleteObject(f_sub);
    DeleteObject(f_body);
    DeleteObject(f_mono);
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
        case EXD_PKT_AUDIO_CONFIG: {
            if (hdr->payload_len < sizeof(exd_audio_config_t) || !payload || !app->aud) return;
            exd_audio_config_t acfg;
            memcpy(&acfg, payload, sizeof(acfg));
            if (win_audio_configure(app->aud, &acfg) == 0) {
                char lbl[32];
                win_audio_get_label(app->aud, lbl, sizeof(lbl));
                win_decoder_set_audio_label(app->dec, lbl);
            }
            break;
        }
        case EXD_PKT_AUDIO_FRAME: {
            if (hdr->payload_len == 0 || !payload || !app->aud) return;
            win_audio_push_pcm(app->aud, payload, hdr->payload_len);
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

        /* Check live Windows USB driver state via SetupAPI before probing libusb */
        exd_win_usb_diag_t diag;
        win_usb_diagnose_driver(&diag);

        int rc = aoa_open_or_switch(app->usb_ctx, app->cfg.aoa_description, app->cfg.verbose, &aoa);
        if (rc != 0) {
            /* Re-run SetupAPI diagnosis after switch attempt (e.g., phone may now be 18D1:2D00 without WinUSB!) */
            win_usb_diagnose_driver(&diag);

            if (rc == LIBUSB_ERROR_NOT_SUPPORTED || rc == LIBUSB_ERROR_ACCESS ||
                diag.state == WIN_USB_DIAG_SAMSUNG_BAD_DRIVER ||
                diag.state == WIN_USB_DIAG_AOA_BAD_DRIVER) {
                if (diag.state != WIN_USB_DIAG_SAMSUNG_BAD_DRIVER &&
                    diag.state != WIN_USB_DIAG_AOA_BAD_DRIVER) {
                    diag.state = WIN_USB_DIAG_AOA_BAD_DRIVER;
                    diag.vid = EXD_USB_VID_GOOGLE;
                    diag.pid = EXD_USB_PID_AOA;
                    wcsncpy(diag.device_name, L"Android Accessory / Samsung USB", 127);
                    wcsncpy(diag.driver_name, L"(Incompativel com libusb)", 63);
                }
                update_ui_status(app, UI_STATE_BAD_DRIVER, &diag);
                post_title(app->hwnd,
                           L"Exynos USB Video — Driver WinUSB Faltando! Pressione [Z] para abrir o Zadig");
                maybe_show_driver_popup(app, &diag);
            } else {
                app->popup_shown_vidpid = 0;
                update_ui_status(app, UI_STATE_WAITING, &diag);
                post_title(app->hwnd,
                           L"Exynos USB Video v0.2.0 (Win7+) — Aguardando Samsung Galaxy (USB AOA)...");
            }

            if (!app->cfg.wait_for_device) {
                PostMessageW(app->hwnd, WM_CLOSE, 0, 0);
                break;
            }
            for (int i = 0; i < 12 && !atomic_load(&app->quit); i++) {
                Sleep(50);
            }
            continue;
        }

        app->popup_shown_vidpid = 0;
        atomic_store(&app->session_disconnected, false);
        exd_usb_stream_t *stream = usb_stream_start(&aoa, on_usb_packet, on_usb_disconnect,
                                                    app, app->cfg.verbose);
        if (!stream) {
            aoa_close(&aoa);
            Sleep(500);
            continue;
        }

        win_input_bind_session(app->inp, &aoa, stream, app->dec);
        update_ui_status(app, UI_STATE_CONNECTED_WAIT_STREAM, NULL);
        post_title(app->hwnd,
                   L"Exynos USB Video — USB AOA Conectado! Aguardando stream do celular...");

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
        win_audio_reset(app->aud);
        win_decoder_reset_session(app->dec);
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

        case WM_EXD_UPDATE_STATUS:
            if (app && (!app->dec || !win_decoder_has_frame(app->dec))) {
                InvalidateRect(hwnd, NULL, FALSE);
            }
            return 0;

        case WM_SIZE:
            if (app && app->dec && wp != SIZE_MINIMIZED) {
                win_decoder_on_resize(app->dec, LOWORD(lp), HIWORD(lp));
                if (!win_decoder_has_frame(app->dec)) {
                    InvalidateRect(hwnd, NULL, FALSE);
                }
            }
            return 0;

        case WM_ERASEBKGND:
            return 1; /* Direct3D or our custom GDI dashboard owns the full client area */

        case WM_PAINT: {
            PAINTSTRUCT ps;
            HDC hdc = BeginPaint(hwnd, &ps);
            if (!app || !app->dec || !win_decoder_has_frame(app->dec)) {
                RECT rc;
                GetClientRect(hwnd, &rc);
                paint_status_dashboard(hwnd, hdc, &rc, app);
            }
            EndPaint(hwnd, &ps);
            return 0;
        }

        case WM_KEYDOWN:
            if (app && (!app->dec || !win_decoder_has_frame(app->dec))) {
                if (wp == 'Z') {
                    ShellExecuteW(NULL, L"open", L"https://zadig.akeo.ie/", NULL, NULL, SW_SHOWNORMAL);
                    return 0;
                }
                if (wp == 'D') {
                    ShellExecuteW(NULL, L"open", L"devmgmt.msc", NULL, NULL, SW_SHOWNORMAL);
                    return 0;
                }
            }
            /* Fall through to input forwarder for F11 / RightCtrl hotkeys */
            if (app && app->inp) {
                bool tog_fs = false, do_quit = false;
                if (win_input_handle_msg(app->inp, msg, wp, lp, &tog_fs, &do_quit)) {
                    if (tog_fs) toggle_fullscreen(app);
                    if (do_quit) DestroyWindow(hwnd);
                    return 0;
                }
            }
            return DefWindowProcW(hwnd, msg, wp, lp);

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
        "ExynosXclipseReceiver.exe v0.2.0 — USB 2.0 AOA Display + Studio Lossless Audio (Windows 7+)\n\n"
        "Options:\n"
        "  -f, --fullscreen        Start borderless fullscreen\n"
        "  -n, --no-wait           Exit if no Samsung/AOA phone is connected\n"
        "  -s, --vsync             Enable VSync (default OFF for lowest latency)\n"
        "  -t, --touch-mouse       Inject clicks as touchscreen instead of mouse\n"
        "  -b, --benchmark         Enable glass-to-glass latency overlay on connect\n"
        "      --sw-decode         Force multi-core SSE4/AVX CPU HEVC decode\n"
        "      --d3d9              Force Direct3D 9Ex renderer (Win7 / legacy GPUs like HD 5450)\n"
        "      --no-driver-popup   Disable WinUSB/Zadig popup dialog (still shown inside window)\n"
        "  -v, --verbose           Verbose console diagnostics\n\n"
        "Hotkeys:\n"
        "  Z (while disconnected)  Open Zadig download page (https://zadig.akeo.ie/)\n"
        "  D (while disconnected)  Open Windows Device Manager (devmgmt.msc)\n"
        "  F11 or RightCtrl+F      Toggle Fullscreen\n"
        "  RightCtrl+B             Toggle Latency Benchmark HUD on phone\n"
        "  RightCtrl+R             Request immediate HEVC IDR keyframe\n"
        "  RightCtrl+T             Toggle Mouse vs Touchscreen injection\n"
        "  RightCtrl+Q             Disconnect & Quit\n";
    if (AttachConsole(ATTACH_PARENT_PROCESS)) {
        FILE *fp = NULL;
        freopen_s(&fp, "CONOUT$", "w", stdout);
        fputs(help, stdout);
        fflush(stdout);
    } else {
        MessageBoxA(NULL, help, "Exynos USB Video v0.2.0 (Win7–Win11)", MB_OK | MB_ICONINFORMATION);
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
        else if (strcmp(a, "--no-driver-popup") == 0) cfg.no_driver_popup = true;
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
    InitializeCriticalSection(&app.ui_cs);
    g_app = &app;

    if (libusb_init(&app.usb_ctx) != 0) {
        MessageBoxW(NULL, L"Failed to initialize libusb-1.0.", L"Exynos USB Video", MB_ICONERROR);
        DeleteCriticalSection(&app.ui_cs);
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

    RECT wr = { 0, 0, 1024, 620 };
    AdjustWindowRect(&wr, WS_OVERLAPPEDWINDOW, FALSE);

    app.hwnd = CreateWindowExW(
        0, wc.lpszClassName,
        L"Exynos USB Video v0.2.0 (Win7+) — Aguardando Samsung Galaxy (USB AOA)...",
        WS_OVERLAPPEDWINDOW,
        CW_USEDEFAULT, CW_USEDEFAULT,
        wr.right - wr.left, wr.bottom - wr.top,
        NULL, NULL, hInst, NULL
    );
    if (!app.hwnd) {
        libusb_exit(app.usb_ctx);
        DeleteCriticalSection(&app.ui_cs);
        timeEndPeriod(1);
        return 1;
    }

    ShowWindow(app.hwnd, nCmdShow);
    UpdateWindow(app.hwnd);

    app.dec = win_decoder_create(app.hwnd, &cfg);
    if (!app.dec) {
        MessageBoxW(app.hwnd,
                    L"Failed to initialize video decoder.",
                    L"Exynos USB Video", MB_ICONERROR);
        DestroyWindow(app.hwnd);
        libusb_exit(app.usb_ctx);
        DeleteCriticalSection(&app.ui_cs);
        timeEndPeriod(1);
        return 1;
    }

    app.aud = win_audio_create(cfg.verbose);
    app.inp = win_input_create(app.hwnd, &cfg);
    if (cfg.fullscreen) {
        toggle_fullscreen(&app);
    }

    InvalidateRect(app.hwnd, NULL, FALSE);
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
    win_audio_destroy(app.aud);
    win_decoder_destroy(app.dec);
    libusb_exit(app.usb_ctx);
    DeleteCriticalSection(&app.ui_cs);
    timeEndPeriod(1);
    return 0;
}
