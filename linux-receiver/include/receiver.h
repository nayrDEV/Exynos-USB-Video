#ifndef EXYNOS_DISPLAY_RECEIVER_H
#define EXYNOS_DISPLAY_RECEIVER_H

#include <stdbool.h>
#include <stdint.h>
#include <stddef.h>
#include <libusb-1.0/libusb.h>

#include "protocol.h"

#ifdef __cplusplus
extern "C" {
#endif

/* Monotonic clock helper (nanoseconds) */
uint64_t exd_now_ns(void);

/* ============================================================================
 * Runtime Configuration
 * ============================================================================ */
typedef struct {
    bool        wait_for_device;   /* Wait & auto-reconnect on USB attach/detach */
    bool        fullscreen;        /* Start fullscreen (Desktop) */
    bool        vsync;             /* Enable VSync (default false for min latency) */
    bool        force_sw_decode;   /* Disable VA-API hardware decode */
    bool        touch_mouse;       /* Inject mouse clicks as touchscreen events */
    bool        benchmark_on_start;/* Request benchmark overlay immediately */
    bool        verbose;           /* Verbose logging */
    const char *aoa_description;   /* AOA description string (default MIRROR_NATIVE) */
    const char *vaapi_device;      /* Optional DRM render node, e.g. /dev/dri/renderD128 */
} exd_config_t;

/* ============================================================================
 * AOA 2.0 Handshake & Kernel HID
 * ============================================================================ */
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
    bool                  kernel_driver_detached;
    bool                  gamepad_hid_registered;
    uint16_t              gamepad_hid_id;
} exd_aoa_device_t;

int  aoa_open_or_switch(libusb_context *ctx,
                        const char *description,
                        bool verbose,
                        exd_aoa_device_t *out_dev);
void aoa_close(exd_aoa_device_t *dev);

/* AOA 2.0 native kernel HID for Gamepads (Switch emulators / native InputDevice) */
int  aoa_hid_register_gamepad(exd_aoa_device_t *dev, uint16_t hid_id);
int  aoa_hid_send_gamepad_report(exd_aoa_device_t *dev, const exd_aoa_gamepad_report_t *report);
void aoa_hid_unregister_gamepad(exd_aoa_device_t *dev);

/* ============================================================================
 * Decoder & Renderer Backend (VA-API+SDL2 Desktop OR RKMPP+DRM/KMS Radxa)
 * ============================================================================ */
typedef struct exd_decoder exd_decoder_t;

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
    uint64_t usb_seq_gaps;
    double   avg_decode_ms;
    double   avg_rx_to_present_ms;
    double   fps;
    uint32_t width;
    uint32_t height;
    uint16_t source_fps;
    bool     using_hw_decode;
    bool     using_zero_copy;
} exd_stats_t;

exd_decoder_t *decoder_create(const exd_config_t *cfg);
void           decoder_destroy(exd_decoder_t *dec);
int            decoder_configure(exd_decoder_t *dec,
                                 const exd_video_config_t *vcfg,
                                 const uint8_t *csd,
                                 size_t csd_len);
int            decoder_submit_packet(exd_decoder_t *dec,
                                     const uint8_t *data,
                                     size_t len,
                                     uint64_t phone_ts_ns,
                                     uint64_t host_rx_ns,
                                     uint16_t flags);
/* Present latest decoded frame on main/UI thread (returns 1 if frame rendered, 0 if idle) */
int            decoder_present_latest(exd_decoder_t *dec);
/* Block with 0ms wakeup latency until either a new decoded frame or input event arrives */
void           decoder_wait_event(exd_decoder_t *dec, int timeout_ms);
void           decoder_toggle_fullscreen(exd_decoder_t *dec);
void           decoder_get_viewport(exd_decoder_t *dec, exd_viewport_t *vp);
void           decoder_get_stats(exd_decoder_t *dec, exd_stats_t *stats);
void           decoder_note_seq_gap(exd_decoder_t *dec);
void           decoder_update_title(exd_decoder_t *dec, const char *status_override);

/* ============================================================================
 * Asynchronous USB Bulk Stream Engine
 * ============================================================================ */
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

/* ============================================================================
 * Studio Lossless LPCM Audio Output (SDL2 Audio on Desktop)
 * ============================================================================ */
typedef struct exd_audio exd_audio_t;

exd_audio_t *audio_create(bool verbose);
void         audio_destroy(exd_audio_t *aud);
int          audio_configure(exd_audio_t *aud, const exd_audio_config_t *acfg);
void         audio_push_pcm(exd_audio_t *aud, const uint8_t *pcm, size_t len);
void         audio_reset(exd_audio_t *aud);

/* ============================================================================
 * Input Forwarder (SDL2 Desktop / evdev Radxa + AOA HID Gamepad)
 * ============================================================================ */
typedef struct exd_input exd_input_t;

exd_input_t *input_create(const exd_config_t *cfg);
void         input_destroy(exd_input_t *inp);
void         input_bind_session(exd_input_t *inp,
                                exd_aoa_device_t *aoa_dev,
                                exd_usb_stream_t *stream,
                                exd_decoder_t *dec);
void         input_unbind_session(exd_input_t *inp);
/* Poll host input events (returns false if user requested quit) */
bool         input_poll(exd_input_t *inp);

#ifdef __cplusplus
}
#endif

#endif /* EXYNOS_DISPLAY_RECEIVER_H */
