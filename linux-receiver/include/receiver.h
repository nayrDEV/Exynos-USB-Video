#ifndef EXYNOS_DISPLAY_RECEIVER_H
#define EXYNOS_DISPLAY_RECEIVER_H

#include "exd_common.h"

#ifdef __cplusplus
extern "C" {
#endif

/* ============================================================================
 * Runtime Configuration (Linux Desktop)
 * ============================================================================ */
typedef struct {
    bool        wait_for_device;   /* Wait & auto-reconnect on USB attach/detach */
    bool        fullscreen;        /* Start fullscreen */
    bool        vsync;             /* Enable VSync (default false for min latency) */
    bool        force_sw_decode;   /* Disable VA-API hardware decode */
    bool        touch_mouse;       /* Inject mouse clicks as touchscreen events */
    bool        benchmark_on_start;/* Request benchmark overlay immediately */
    bool        verbose;           /* Verbose logging */
    const char *aoa_description;   /* AOA description string (default MIRROR_NATIVE) */
    const char *vaapi_device;      /* Optional DRM render node, e.g. /dev/dri/renderD128 */
} exd_config_t;

/* ============================================================================
 * Decoder & Renderer Backend (VA-API + Zero-Copy EGL DMA-BUF + SDL2)
 * ============================================================================ */
typedef struct exd_decoder exd_decoder_t;

typedef struct {
    uint64_t frames_received;
    uint64_t frames_decoded;
    uint64_t frames_presented;
    uint64_t frames_superseded;
    double   avg_decode_ms;
    double   avg_swap_ms;
    double   avg_rx_to_present_ms;
    double   avg_usb_rtt_ms;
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
int            decoder_present_latest(exd_decoder_t *dec);
void           decoder_wait_event(exd_decoder_t *dec, int timeout_ms);
void           decoder_toggle_fullscreen(exd_decoder_t *dec);
void           decoder_get_viewport(exd_decoder_t *dec, exd_viewport_t *vp);
void           decoder_get_stats(exd_decoder_t *dec, exd_stats_t *stats);
void           decoder_note_usb_rtt(exd_decoder_t *dec, double rtt_ms);
void           decoder_update_title(exd_decoder_t *dec, const char *status_override);

/* ============================================================================
 * Studio Lossless LPCM Audio Output (SDL2 Audio)
 * ============================================================================ */
typedef struct exd_audio exd_audio_t;

exd_audio_t *audio_create(bool verbose);
void         audio_destroy(exd_audio_t *aud);
int          audio_configure(exd_audio_t *aud, const exd_audio_config_t *acfg);
void         audio_push_pcm(exd_audio_t *aud, const uint8_t *pcm, size_t len);
void         audio_reset(exd_audio_t *aud);

/* ============================================================================
 * Input Forwarder (SDL2 Desktop + AOA 2.0 Kernel HID Gamepad)
 * ============================================================================ */
typedef struct exd_input exd_input_t;

exd_input_t *input_create(const exd_config_t *cfg);
void         input_destroy(exd_input_t *inp);
void         input_bind_session(exd_input_t *inp,
                                exd_aoa_device_t *aoa_dev,
                                exd_usb_stream_t *stream,
                                exd_decoder_t *dec);
void         input_unbind_session(exd_input_t *inp);
bool         input_poll(exd_input_t *inp);

#ifdef __cplusplus
}
#endif

#endif /* EXYNOS_DISPLAY_RECEIVER_H */
