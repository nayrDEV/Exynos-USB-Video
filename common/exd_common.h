#ifndef EXYNOS_DISPLAY_COMMON_H
#define EXYNOS_DISPLAY_COMMON_H

#include <stdbool.h>
#include <stdint.h>
#include <stddef.h>
#include <libusb-1.0/libusb.h>

#include "../linux-receiver/include/protocol.h"

#ifdef __cplusplus
extern "C" {
#endif

/* Monotonic clock helper (nanoseconds) — implemented per platform */
uint64_t exd_now_ns(void);

/*
 * Fast Annex-B HEVC VPS detector (NAL unit type 32 = 0x40 >> 1).
 * Scans the start of an IDR/keyframe access unit so the PC decoder skips
 * redundant malloc + 2x memcpy CSD prepending when the encoder already
 * prepended VPS/SPS/PPS inline (prepend-sps-pps-to-idr-frames=1).
 */
static inline bool exd_hevc_has_vps(const uint8_t *buf, size_t len) {
    if (!buf || len < 5u) return false;
    size_t limit = (len < 64u) ? len : 64u;
    size_t i = 0;
    while (i + 3u < limit) {
        if (buf[i] == 0u && buf[i + 1u] == 0u) {
            size_t nal_off = 0;
            if (buf[i + 2u] == 1u) {
                nal_off = i + 3u;
            } else if (i + 4u < limit && buf[i + 2u] == 0u && buf[i + 3u] == 1u) {
                nal_off = i + 4u;
            }
            if (nal_off > 0u && nal_off < len) {
                uint8_t nal_type = (uint8_t)((buf[nal_off] >> 1) & 0x3Fu);
                if (nal_type == 32u) return true;
                i = nal_off + 1u;
                continue;
            }
        }
        i++;
    }
    return false;
}

/* High-precision sliding-window FPS meter (500 ms window, 250 ms title refresh — 2x faster & smoother) */
#define EXD_FPS_RING_CAP       256u
#define EXD_FPS_RING_MASK      (EXD_FPS_RING_CAP - 1u)
#define EXD_FPS_WINDOW_NS      500000000ULL
#define EXD_TITLE_INTERVAL_NS  250000000ULL

typedef struct {
    uint64_t ts[EXD_FPS_RING_CAP];
    uint32_t head;
    uint32_t count;
    uint64_t last_ts_ns;
    bool     has_last;
} exd_fps_meter_t;

static inline void exd_fps_meter_reset(exd_fps_meter_t *m) {
    if (!m) return;
    m->head = 0;
    m->count = 0;
    m->last_ts_ns = 0;
    m->has_last = false;
}

static inline double exd_fps_meter_tick(exd_fps_meter_t *m, uint64_t now_ns) {
    if (!m) return 0.0;

    uint64_t prev_ns = m->last_ts_ns;
    bool had_prev = m->has_last;
    m->last_ts_ns = now_ns;
    m->has_last = true;

    if (m->count == EXD_FPS_RING_CAP) {
        m->head = (m->head + 1u) & EXD_FPS_RING_MASK;
        m->count--;
    }

    uint32_t tail = (m->head + m->count) & EXD_FPS_RING_MASK;
    m->ts[tail] = now_ns;
    m->count++;

    while (m->count > 1u && now_ns > m->ts[m->head] &&
           (now_ns - m->ts[m->head]) > EXD_FPS_WINDOW_NS) {
        m->head = (m->head + 1u) & EXD_FPS_RING_MASK;
        m->count--;
    }

    if (m->count >= 2u && now_ns > m->ts[m->head]) {
        uint64_t span_ns = now_ns - m->ts[m->head];
        return (double)(m->count - 1u) * 1e9 / (double)span_ns;
    }
    if (had_prev && now_ns > prev_ns) {
        return 1e9 / (double)(now_ns - prev_ns);
    }
    return 0.0;
}

typedef struct {
    int video_x;
    int video_y;
    int video_w;
    int video_h;
    int source_w;
    int source_h;
} exd_viewport_t;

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
#ifndef _WIN32
    bool                  kernel_driver_detached;
#endif
    bool                  gamepad_hid_registered;
    uint16_t              gamepad_hid_id;
} exd_aoa_device_t;

/* AOA 2.0 Handshake & Kernel HID Gamepad */
int  aoa_open_or_switch(libusb_context *ctx,
                        const char *description,
                        bool verbose,
                        exd_aoa_device_t *out_dev);
void aoa_close(exd_aoa_device_t *dev);
int  aoa_hid_register_gamepad(exd_aoa_device_t *dev, uint16_t hid_id);
int  aoa_hid_send_gamepad_report(exd_aoa_device_t *dev, const exd_aoa_gamepad_report_t *report);
void aoa_hid_unregister_gamepad(exd_aoa_device_t *dev);

/* Asynchronous libusb Bulk IN/OUT Stream Engine */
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

#ifdef __cplusplus
}
#endif

#endif /* EXYNOS_DISPLAY_COMMON_H */
