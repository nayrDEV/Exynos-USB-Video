#define _POSIX_C_SOURCE 200809L

#include "receiver.h"

#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/time.h>

#define USB_IN_NUM_TRANSFERS   8
#define USB_IN_TRANSFER_SIZE   (64u * 1024u) /* 64 KiB per URB -> 512 KiB in flight */
#define USB_OUT_TIMEOUT_MS     250

typedef enum {
    PARSE_HEADER = 0,
    PARSE_PAYLOAD = 1,
} parse_state_t;

struct exd_usb_stream {
    exd_aoa_device_t    *dev;
    exd_packet_cb_t      on_packet;
    exd_disconnect_cb_t  on_disconnect;
    void                *userdata;
    bool                 verbose;

    pthread_t            event_thread;
    atomic_bool          running;
    atomic_bool          alive;
    atomic_int           active_in_transfers;
    atomic_int           active_out_transfers;
    atomic_uint_least32_t out_seq;

    struct libusb_transfer *in_xfers[USB_IN_NUM_TRANSFERS];
    uint8_t                *in_bufs[USB_IN_NUM_TRANSFERS];

    /* Framing state (owned exclusively by event_thread callbacks) */
    parse_state_t        parse_state;
    uint8_t              hdr_buf[sizeof(exd_packet_header_t)];
    size_t               hdr_pos;
    exd_packet_header_t  cur_hdr;
    uint8_t             *payload_buf;
    size_t               payload_cap;
    size_t               payload_pos;
    bool                 have_rx_seq;
    uint32_t             last_rx_seq;
    uint64_t             last_idr_req_ns;
};

static inline uint32_t read_le32(const uint8_t *p) {
    return (uint32_t)p[0] |
           ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) |
           ((uint32_t)p[3] << 24);
}

static void maybe_request_idr_throttled(exd_usb_stream_t *s, const char *reason) {
    uint64_t now = exd_now_ns();
    if (now - s->last_idr_req_ns < 80000000ULL) { /* Throttle to max 1 IDR req / 80ms */
        return;
    }
    s->last_idr_req_ns = now;
    fprintf(stderr, "[USB] %s -> requesting immediate IDR sync frame\n", reason);
    usb_stream_request_idr(s);
}

static bool ensure_payload_capacity(exd_usb_stream_t *s, size_t needed) {
    if (needed <= s->payload_cap) {
        return true;
    }
    size_t new_cap = (needed + 65535u) & ~65535u;
    uint8_t *nb = (uint8_t *)realloc(s->payload_buf, new_cap);
    if (!nb) {
        return false;
    }
    s->payload_buf = nb;
    s->payload_cap = new_cap;
    return true;
}

static void feed_stream_bytes(exd_usb_stream_t *s, const uint8_t *data, size_t len, uint64_t rx_ns) {
    size_t off = 0;
    while (off < len) {
        if (s->parse_state == PARSE_HEADER) {
            size_t need = sizeof(exd_packet_header_t) - s->hdr_pos;
            size_t take = (len - off < need) ? (len - off) : need;
            memcpy(s->hdr_buf + s->hdr_pos, data + off, take);
            s->hdr_pos += take;
            off += take;

            if (s->hdr_pos < sizeof(exd_packet_header_t)) {
                continue;
            }

            uint32_t magic = read_le32(s->hdr_buf);
            if (magic != EXD_MAGIC) {
                /* Slide window by 1 byte to resynchronize on EXD_MAGIC */
                memmove(s->hdr_buf, s->hdr_buf + 1, sizeof(exd_packet_header_t) - 1);
                s->hdr_pos = sizeof(exd_packet_header_t) - 1;
                maybe_request_idr_throttled(s, "USB stream magic resync");
                continue;
            }

            memcpy(&s->cur_hdr, s->hdr_buf, sizeof(exd_packet_header_t));
            s->hdr_pos = 0;

            if (s->cur_hdr.version != EXD_PROTO_VERSION ||
                s->cur_hdr.payload_len > EXD_MAX_PAYLOAD_SIZE) {
                maybe_request_idr_throttled(s, "Invalid packet header/length");
                continue;
            }

            /* Sequence gap check for instant IDR recovery */
            if (s->have_rx_seq && s->cur_hdr.seq != s->last_rx_seq + 1u) {
                maybe_request_idr_throttled(s, "Packet sequence gap detected");
            }
            s->have_rx_seq = true;
            s->last_rx_seq = s->cur_hdr.seq;

            if (s->cur_hdr.payload_len == 0) {
                if (s->on_packet) {
                    s->on_packet(&s->cur_hdr, NULL, rx_ns, s->userdata);
                }
            } else {
                if (!ensure_payload_capacity(s, s->cur_hdr.payload_len)) {
                    fprintf(stderr, "[USB] Out of memory for payload (%u bytes)\n",
                            s->cur_hdr.payload_len);
                    s->parse_state = PARSE_HEADER;
                    continue;
                }
                s->payload_pos = 0;
                s->parse_state = PARSE_PAYLOAD;
            }
        } else {
            size_t need = s->cur_hdr.payload_len - s->payload_pos;
            size_t take = (len - off < need) ? (len - off) : need;
            memcpy(s->payload_buf + s->payload_pos, data + off, take);
            s->payload_pos += take;
            off += take;

            if (s->payload_pos == s->cur_hdr.payload_len) {
                if (s->on_packet) {
                    s->on_packet(&s->cur_hdr, s->payload_buf, rx_ns, s->userdata);
                }
                s->payload_pos = 0;
                s->parse_state = PARSE_HEADER;
            }
        }
    }
}

static void LIBUSB_CALL bulk_in_cb(struct libusb_transfer *xfer) {
    exd_usb_stream_t *s = (exd_usb_stream_t *)xfer->user_data;
    uint64_t rx_ns = exd_now_ns();

    if (xfer->status == LIBUSB_TRANSFER_COMPLETED) {
        if (xfer->actual_length > 0) {
            feed_stream_bytes(s, xfer->buffer, (size_t)xfer->actual_length, rx_ns);
        }
    } else if (xfer->status == LIBUSB_TRANSFER_TIMED_OUT) {
        /* Normal idle timeout when screen is completely static */
    } else if (xfer->status == LIBUSB_TRANSFER_CANCELLED) {
        atomic_fetch_sub(&s->active_in_transfers, 1);
        return;
    } else {
        /* LIBUSB_TRANSFER_NO_DEVICE / STALL / ERROR / OVERFLOW */
        if (atomic_exchange(&s->alive, false)) {
            fprintf(stderr, "[USB] Bulk IN disconnected/error (status=%d)\n", xfer->status);
            if (s->on_disconnect) {
                s->on_disconnect(s->userdata);
            }
        }
        atomic_fetch_sub(&s->active_in_transfers, 1);
        return;
    }

    if (atomic_load(&s->running) && atomic_load(&s->alive)) {
        int rc = libusb_submit_transfer(xfer);
        if (rc != 0) {
            if (atomic_exchange(&s->alive, false)) {
                fprintf(stderr, "[USB] Resubmit Bulk IN failed: %s\n", libusb_error_name(rc));
                if (s->on_disconnect) {
                    s->on_disconnect(s->userdata);
                }
            }
            atomic_fetch_sub(&s->active_in_transfers, 1);
        }
    } else {
        atomic_fetch_sub(&s->active_in_transfers, 1);
    }
}

static void *usb_event_loop(void *arg) {
    exd_usb_stream_t *s = (exd_usb_stream_t *)arg;
    struct timeval tv = { .tv_sec = 0, .tv_usec = 20000 }; /* 20 ms poll */

    while (atomic_load(&s->running) ||
           atomic_load(&s->active_in_transfers) > 0 ||
           atomic_load(&s->active_out_transfers) > 0) {
        int rc = libusb_handle_events_timeout_completed(s->dev->usb_ctx, &tv, NULL);
        if (rc != 0 && rc != LIBUSB_ERROR_INTERRUPTED) {
            if (atomic_exchange(&s->alive, false)) {
                fprintf(stderr, "[USB] Event loop error: %s\n", libusb_error_name(rc));
                if (s->on_disconnect) {
                    s->on_disconnect(s->userdata);
                }
            }
            break;
        }
    }
    return NULL;
}

exd_usb_stream_t *usb_stream_start(exd_aoa_device_t *dev,
                                   exd_packet_cb_t on_packet,
                                   exd_disconnect_cb_t on_disconnect,
                                   void *userdata,
                                   bool verbose) {
    if (!dev || !dev->dev_handle) {
        return NULL;
    }

    exd_usb_stream_t *s = (exd_usb_stream_t *)calloc(1, sizeof(*s));
    if (!s) {
        return NULL;
    }

    s->dev = dev;
    s->on_packet = on_packet;
    s->on_disconnect = on_disconnect;
    s->userdata = userdata;
    s->verbose = verbose;
    atomic_init(&s->running, true);
    atomic_init(&s->alive, true);
    atomic_init(&s->active_in_transfers, 0);
    atomic_init(&s->active_out_transfers, 0);
    atomic_init(&s->out_seq, 0);

    /* Pre-allocate 512 KiB reassembly buffer */
    s->payload_cap = 512u * 1024u;
    s->payload_buf = (uint8_t *)malloc(s->payload_cap);
    if (!s->payload_buf) {
        free(s);
        return NULL;
    }

    for (int i = 0; i < USB_IN_NUM_TRANSFERS; i++) {
        s->in_bufs[i] = (uint8_t *)malloc(USB_IN_TRANSFER_SIZE);
        s->in_xfers[i] = libusb_alloc_transfer(0);
        if (!s->in_bufs[i] || !s->in_xfers[i]) {
            usb_stream_stop(s);
            return NULL;
        }
        libusb_fill_bulk_transfer(
            s->in_xfers[i],
            dev->dev_handle,
            dev->ep_in,
            s->in_bufs[i],
            (int)USB_IN_TRANSFER_SIZE,
            bulk_in_cb,
            s,
            500 /* 500 ms idle timeout */
        );
        atomic_fetch_add(&s->active_in_transfers, 1);
        int rc = libusb_submit_transfer(s->in_xfers[i]);
        if (rc != 0) {
            atomic_fetch_sub(&s->active_in_transfers, 1);
            fprintf(stderr, "[USB] Failed to submit initial Bulk IN URB #%d: %s\n",
                    i, libusb_error_name(rc));
            usb_stream_stop(s);
            return NULL;
        }
    }

    if (pthread_create(&s->event_thread, NULL, usb_event_loop, s) != 0) {
        fprintf(stderr, "[USB] Failed to create USB event thread\n");
        usb_stream_stop(s);
        return NULL;
    }

    if (verbose) {
        fprintf(stderr, "[USB] Async Bulk IN ring started (%d x %u KiB URBs in flight)\n",
                USB_IN_NUM_TRANSFERS, USB_IN_TRANSFER_SIZE / 1024u);
    }
    return s;
}

void usb_stream_stop(exd_usb_stream_t *s) {
    if (!s) {
        return;
    }

    /* Send best-effort STOP control packet if still connected */
    if (atomic_load(&s->alive)) {
        usb_stream_send_packet(s, EXD_PKT_CTRL_STOP, EXD_FLAG_NONE, NULL, 0);
    }

    atomic_store(&s->running, false);
    atomic_store(&s->alive, false);

    for (int i = 0; i < USB_IN_NUM_TRANSFERS; i++) {
        if (s->in_xfers[i]) {
            libusb_cancel_transfer(s->in_xfers[i]);
        }
    }

    if (s->event_thread) {
        pthread_join(s->event_thread, NULL);
    }

    for (int i = 0; i < USB_IN_NUM_TRANSFERS; i++) {
        if (s->in_xfers[i]) {
            libusb_free_transfer(s->in_xfers[i]);
        }
        free(s->in_bufs[i]);
    }
    free(s->payload_buf);
    free(s);
}

bool usb_stream_is_alive(const exd_usb_stream_t *s) {
    return s && atomic_load(&s->alive);
}

static void LIBUSB_CALL bulk_out_cb(struct libusb_transfer *xfer) {
    exd_usb_stream_t *s = (exd_usb_stream_t *)xfer->user_data;
    if (xfer->status != LIBUSB_TRANSFER_COMPLETED &&
        xfer->status != LIBUSB_TRANSFER_CANCELLED &&
        s && s->verbose) {
        fprintf(stderr, "[USB] Bulk OUT transfer ended with status=%d\n", xfer->status);
    }
    if (s) {
        atomic_fetch_sub(&s->active_out_transfers, 1);
    }
    free(xfer->buffer);
    libusb_free_transfer(xfer);
}

int usb_stream_send_packet(exd_usb_stream_t *s,
                           uint8_t pkt_type,
                           uint16_t flags,
                           const void *payload,
                           uint32_t payload_len) {
    if (!s || !atomic_load(&s->alive) || !s->dev || !s->dev->dev_handle) {
        return LIBUSB_ERROR_NO_DEVICE;
    }

    size_t total = sizeof(exd_packet_header_t) + payload_len;
    uint8_t *buf = (uint8_t *)malloc(total);
    if (!buf) {
        return LIBUSB_ERROR_NO_MEM;
    }

    exd_packet_header_t hdr;
    hdr.magic = EXD_MAGIC;
    hdr.version = EXD_PROTO_VERSION;
    hdr.type = pkt_type;
    hdr.flags = flags;
    hdr.seq = atomic_fetch_add(&s->out_seq, 1) + 1u;
    hdr.payload_len = payload_len;
    hdr.timestamp_ns = exd_now_ns();

    memcpy(buf, &hdr, sizeof(hdr));
    if (payload && payload_len > 0) {
        memcpy(buf + sizeof(hdr), payload, payload_len);
    }

    struct libusb_transfer *xfer = libusb_alloc_transfer(0);
    if (!xfer) {
        free(buf);
        return LIBUSB_ERROR_NO_MEM;
    }

    libusb_fill_bulk_transfer(
        xfer,
        s->dev->dev_handle,
        s->dev->ep_out,
        buf,
        (int)total,
        bulk_out_cb,
        s,
        USB_OUT_TIMEOUT_MS
    );

    atomic_fetch_add(&s->active_out_transfers, 1);
    int rc = libusb_submit_transfer(xfer);
    if (rc != 0) {
        atomic_fetch_sub(&s->active_out_transfers, 1);
        free(buf);
        libusb_free_transfer(xfer);
    }
    return rc;
}

int usb_stream_request_idr(exd_usb_stream_t *s) {
    return usb_stream_send_packet(s, EXD_PKT_CTRL_IDR_REQ, EXD_FLAG_NONE, NULL, 0);
}

int usb_stream_toggle_benchmark(exd_usb_stream_t *s, uint8_t mode) {
    return usb_stream_send_packet(s, EXD_PKT_CTRL_BENCH, EXD_FLAG_NONE, &mode, 1);
}
