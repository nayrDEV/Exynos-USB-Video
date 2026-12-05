#ifndef EXYNOS_WIN_RECEIVER_H
#define EXYNOS_WIN_RECEIVER_H

#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0601
#endif
#ifndef WINVER
#define WINVER 0x0601
#endif

#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <stdbool.h>
#include <stdint.h>
#include <stddef.h>
#include <libusb-1.0/libusb.h>

#include "../../linux-receiver/include/protocol.h"

#ifdef __cplusplus
extern "C" {
#endif

#define WM_EXD_FRAME_READY   (WM_APP + 1)
#define WM_EXD_UPDATE_TITLE  (WM_APP + 2)
#define WM_EXD_UPDATE_STATUS (WM_APP + 3)

uint64_t exd_now_ns(void);

typedef struct {
    bool        wait_for_device;
    bool        fullscreen;
    bool        vsync;
    bool        force_sw_decode;
    bool        force_d3d9;
    bool        touch_mouse;
    bool        benchmark_on_start;
    bool        no_driver_popup;
    bool        verbose;
    const char *aoa_description;
} exd_win_config_t;

typedef enum {
    WIN_USB_DIAG_NONE = 0,               /* No Samsung or Android AOA device plugged in */
    WIN_USB_DIAG_SAMSUNG_BAD_DRIVER = 1, /* Samsung 04E8:XXXX lacks WinUSB/libusbK driver */
    WIN_USB_DIAG_AOA_BAD_DRIVER = 2,     /* Android AOA 18D1:2D00/2D01 lacks WinUSB/libusbK driver */
    WIN_USB_DIAG_READY = 3,              /* WinUSB/libusbK bound cleanly */
} exd_win_usb_diag_state_t;

typedef struct {
    exd_win_usb_diag_state_t state;
    uint16_t vid;
    uint16_t pid;
    wchar_t  device_name[128];
    wchar_t  driver_name[64];
    wchar_t  hw_id[160];
} exd_win_usb_diag_t;

typedef struct {
    libusb_context       *usb_ctx;
    libusb_device_handle *dev_handle;
    int                   interface_num;
    uint8_t               ep_in;
    uint8_t               ep_out;
    uint16_t              max_packet_in;
    uint16_t              max_packet_out;
    uint16_t              vid;
    uint16_t              pid;
    bool                  gamepad_hid_registered;
    uint16_t              gamepad_hid_id;
} exd_aoa_device_t;

typedef struct {
    int video_x;
    int video_y;
    int video_w;
    int video_h;
    int source_w;
    int source_h;
} exd_viewport_t;

typedef struct {
    uint64_t frames_received;
    uint64_t frames_decoded;
    uint64_t frames_presented;
    uint64_t frames_superseded;
    double   avg_decode_ms;
    double   avg_rx_to_present_ms;
    double   fps;
    uint32_t width;
    uint32_t height;
    uint16_t source_fps;
    char     backend_name[48];
} exd_stats_t;

/* AOA 2.0 handshake + Kernel HID Gamepad + SetupAPI WinUSB Driver Diagnostics */
void win_usb_diagnose_driver(exd_win_usb_diag_t *out_diag);
int  aoa_open_or_switch(libusb_context *ctx,
                        const char *description,
                        bool verbose,
                        exd_aoa_device_t *out_dev);
void aoa_close(exd_aoa_device_t *dev);
int  aoa_hid_register_gamepad(exd_aoa_device_t *dev, uint16_t hid_id);
int  aoa_hid_send_gamepad_report(exd_aoa_device_t *dev, const exd_aoa_gamepad_report_t *report);
void aoa_hid_unregister_gamepad(exd_aoa_device_t *dev);

/* Async libusb Bulk IN/OUT stream */
typedef struct exd_usb_stream exd_usb_stream_t;
typedef void (*exd_packet_cb_t)(const exd_packet_header_t *hdr,
                                const uint8_t *payload,
                                uint64_t host_rx_ns,
                                void *userdata);
typedef void (*exd_disconnect_cb_t)(void *userdata);

exd_usb_stream_t *usb_stream_start(exd_aoa_device_t *dev,
                                   exd_packet_cb_t on_packet,
                                   exd_disconnect_cb_t on_disconnect,
                                   void *userdata,
                                   bool verbose);
void              usb_stream_stop(exd_usb_stream_t *stream);
bool              usb_stream_is_alive(const exd_usb_stream_t *stream);
int               usb_stream_send_packet(exd_usb_stream_t *stream,
                                         uint8_t pkt_type,
                                         uint16_t flags,
                                         const void *payload,
                                         uint32_t payload_len);
int               usb_stream_request_idr(exd_usb_stream_t *stream);
int               usb_stream_toggle_benchmark(exd_usb_stream_t *stream, uint8_t mode);

/* Hardware HEVC Decoder + D3D11 / D3D9Ex Renderer */
typedef struct exd_win_decoder exd_win_decoder_t;

exd_win_decoder_t *win_decoder_create(HWND hwnd, const exd_win_config_t *cfg);
void               win_decoder_destroy(exd_win_decoder_t *dec);
void               win_decoder_on_resize(exd_win_decoder_t *dec, int width, int height);
int                win_decoder_configure(exd_win_decoder_t *dec,
                                         const exd_video_config_t *vcfg,
                                         const uint8_t *csd,
                                         size_t csd_len);
int                win_decoder_submit_packet(exd_win_decoder_t *dec,
                                             const uint8_t *data,
                                             size_t len,
                                             uint64_t phone_ts_ns,
                                             uint64_t host_rx_ns,
                                             uint16_t flags);
int                win_decoder_present_latest(exd_win_decoder_t *dec);
void               win_decoder_reset_session(exd_win_decoder_t *dec);
bool               win_decoder_has_frame(exd_win_decoder_t *dec);
void               win_decoder_get_viewport(exd_win_decoder_t *dec, exd_viewport_t *vp);
void               win_decoder_get_stats(exd_win_decoder_t *dec, exd_stats_t *stats);
void               win_decoder_set_audio_label(exd_win_decoder_t *dec, const char *label);

/* Studio Lossless LPCM Audio Output (WinMM waveOut — Win7 SP1+ / Win11) */
typedef struct exd_win_audio exd_win_audio_t;

exd_win_audio_t *win_audio_create(bool verbose);
void             win_audio_destroy(exd_win_audio_t *aud);
int              win_audio_configure(exd_win_audio_t *aud, const exd_audio_config_t *acfg);
void             win_audio_push_pcm(exd_win_audio_t *aud, const uint8_t *pcm, size_t len);
void             win_audio_reset(exd_win_audio_t *aud);
void             win_audio_get_label(exd_win_audio_t *aud, char *out_buf, size_t cap);

/* Win32 Mouse/Keyboard + XInput -> AOA HID */
typedef struct exd_win_input exd_win_input_t;

exd_win_input_t *win_input_create(HWND hwnd, const exd_win_config_t *cfg);
void             win_input_destroy(exd_win_input_t *inp);
void             win_input_bind_session(exd_win_input_t *inp,
                                        exd_aoa_device_t *aoa_dev,
                                        exd_usb_stream_t *stream,
                                        exd_win_decoder_t *dec);
void             win_input_unbind_session(exd_win_input_t *inp);
/* Returns true if message was handled as a hotkey or forwarded input */
bool             win_input_handle_msg(exd_win_input_t *inp,
                                      UINT msg,
                                      WPARAM wp,
                                      LPARAM lp,
                                      bool *out_toggle_fullscreen,
                                      bool *out_quit);

#ifdef __cplusplus
}
#endif

#endif /* EXYNOS_WIN_RECEIVER_H */
