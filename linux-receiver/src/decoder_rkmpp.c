#define _POSIX_C_SOURCE 200809L

/*
 * Production Receiver Backend for Radxa ZERO 3W (Rockchip RK3566)
 * Pipeline: USB Bulk HEVC -> Rockchip MPP (rkvdec, immediate_out=1) -> DMA-BUF NV12 -> DRM/KMS Plane Scanout
 * Zero X11/Wayland overhead, Decode-All / Present-Latest depth-1 slot.
 */

#include "receiver.h"

#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <drm_fourcc.h>
#include <xf86drm.h>
#include <xf86drmMode.h>
#include <rockchip/rk_mpi.h>

#define RK_PKT_QUEUE_CAP 32

typedef struct {
    uint8_t *data;
    size_t   len;
    uint64_t phone_ts_ns;
    uint64_t host_rx_ns;
    uint16_t flags;
    bool     is_reconfig;
    exd_video_config_t vcfg;
} rk_pkt_t;

struct exd_decoder {
    exd_config_t cfg;

    /* DRM/KMS direct HDMI scanout */
    int              drm_fd;
    uint32_t         conn_id;
    uint32_t         crtc_id;
    uint32_t         plane_id;
    drmModeModeInfo  mode;
    uint32_t         active_fb_id;
    uint32_t         prev_fb_id;
    MppFrame         active_mpp_frame;
    MppFrame         prev_mpp_frame;

    /* Rockchip MPP decoder */
    MppCtx           mpp_ctx;
    MppApi          *mpp_api;
    MppBufferGroup   frm_grp;
    uint8_t         *csd_buf;
    size_t           csd_len;
    bool             csd_pending;

    /* Packet queue */
    pthread_mutex_t  q_mtx;
    pthread_cond_t   q_cond;
    rk_pkt_t         q_ring[RK_PKT_QUEUE_CAP];
    int              q_head;
    int              q_tail;
    int              q_count;
    bool             thread_running;
    pthread_t        decode_thread;

    /* Strict depth-1 latest decoded MppFrame slot */
    pthread_mutex_t  slot_mtx;
    MppFrame         latest_frame;
    uint64_t         latest_host_rx_ns;
    bool             has_new_frame;

    /* Telemetry */
    pthread_mutex_t  stats_mtx;
    exd_stats_t      stats;
    exd_viewport_t   viewport;
    uint64_t         fps_window_start_ns;
    uint64_t         fps_window_frames;
};

static int init_drm_kms(exd_decoder_t *dec) {
    dec->drm_fd = open("/dev/dri/card0", O_RDWR | O_CLOEXEC);
    if (dec->drm_fd < 0) {
        perror("[DRM] Failed to open /dev/dri/card0");
        return -1;
    }

    drmSetClientCap(dec->drm_fd, DRM_CLIENT_CAP_UNIVERSAL_PLANES, 1);

    drmModeRes *res = drmModeGetResources(dec->drm_fd);
    if (!res) {
        perror("[DRM] drmModeGetResources failed");
        close(dec->drm_fd);
        dec->drm_fd = -1;
        return -1;
    }

    drmModeConnector *conn = NULL;
    for (int i = 0; i < res->count_connectors; i++) {
        drmModeConnector *c = drmModeGetConnector(dec->drm_fd, res->connectors[i]);
        if (!c) continue;
        if (c->connection == DRM_MODE_CONNECTED && c->count_modes > 0) {
            conn = c;
            break;
        }
        drmModeFreeConnector(c);
    }

    if (!conn) {
        fprintf(stderr, "[DRM] No connected HDMI display found\n");
        drmModeFreeResources(res);
        close(dec->drm_fd);
        dec->drm_fd = -1;
        return -1;
    }

    dec->conn_id = conn->connector_id;
    /* Pick preferred mode (or highest refresh rate 1080p mode) */
    dec->mode = conn->modes[0];
    for (int i = 0; i < conn->count_modes; i++) {
        if (conn->modes[i].type & DRM_MODE_TYPE_PREFERRED) {
            dec->mode = conn->modes[i];
            break;
        }
    }

    if (conn->encoder_id) {
        drmModeEncoder *enc = drmModeGetEncoder(dec->drm_fd, conn->encoder_id);
        if (enc) {
            dec->crtc_id = enc->crtc_id;
            drmModeFreeEncoder(enc);
        }
    }
    if (!dec->crtc_id && res->count_crtcs > 0) {
        dec->crtc_id = res->crtcs[0];
    }

    /* Find an overlay or primary plane supporting DRM_FORMAT_NV12 */
    drmModePlaneRes *planes = drmModeGetPlaneResources(dec->drm_fd);
    if (planes) {
        for (uint32_t i = 0; i < planes->count_planes && !dec->plane_id; i++) {
            drmModePlane *pl = drmModeGetPlane(dec->drm_fd, planes->planes[i]);
            if (!pl) continue;
            for (uint32_t f = 0; f < pl->count_formats; f++) {
                if (pl->formats[f] == DRM_FORMAT_NV12) {
                    dec->plane_id = pl->plane_id;
                    break;
                }
            }
            drmModeFreePlane(pl);
        }
        drmModeFreePlaneResources(planes);
    }

    fprintf(stderr, "[DRM] Output HDMI mode: %ux%u@%uHz (conn=%u, crtc=%u, nv12_plane=%u)\n",
            dec->mode.hdisplay, dec->mode.vdisplay, dec->mode.vrefresh,
            dec->conn_id, dec->crtc_id, dec->plane_id);

    drmModeFreeConnector(conn);
    drmModeFreeResources(res);
    return 0;
}

static int init_rkmpp_decoder(exd_decoder_t *dec) {
    if (dec->mpp_ctx) {
        mpp_destroy(dec->mpp_ctx);
        dec->mpp_ctx = NULL;
    }
    if (dec->frm_grp) {
        mpp_buffer_group_put(dec->frm_grp);
        dec->frm_grp = NULL;
    }

    MPP_RET ret = mpp_create(&dec->mpp_ctx, &dec->mpp_api);
    if (ret != MPP_OK) {
        fprintf(stderr, "[RKMPP] mpp_create failed (%d)\n", ret);
        return -1;
    }

    /* Immediate output + fast parser mode for minimum HEVC decode latency */
    RK_U32 immediate = 1;
    RK_U32 fast_parse = 1;
    dec->mpp_api->control(dec->mpp_ctx, MPP_DEC_SET_IMMEDIATE_OUT, &immediate);
    dec->mpp_api->control(dec->mpp_ctx, MPP_DEC_SET_PARSER_FAST_MODE, &fast_parse);

    ret = mpp_init(dec->mpp_ctx, MPP_CTX_DEC, MPP_VIDEO_CodingHEVC);
    if (ret != MPP_OK) {
        fprintf(stderr, "[RKMPP] mpp_init(HEVC) failed (%d)\n", ret);
        mpp_destroy(dec->mpp_ctx);
        dec->mpp_ctx = NULL;
        return -1;
    }

    mpp_buffer_group_get_internal(&dec->frm_grp, MPP_BUFFER_TYPE_DRM);
    dec->mpp_api->control(dec->mpp_ctx, MPP_DEC_SET_EXT_BUF_GROUP, dec->frm_grp);

    pthread_mutex_lock(&dec->stats_mtx);
    dec->stats.using_hw_decode = true;
    dec->stats.using_zero_copy = true;
    pthread_mutex_unlock(&dec->stats_mtx);

    fprintf(stderr, "[RKMPP] Initialized Rockchip RK3566 HEVC hardware decoder (immediate_out=1)\n");
    return 0;
}

static void publish_rk_frame(exd_decoder_t *dec, MppFrame frame, uint64_t host_rx_ns) {
    pthread_mutex_lock(&dec->slot_mtx);
    if (dec->has_new_frame && dec->latest_frame) {
        mpp_frame_deinit(&dec->latest_frame);
        pthread_mutex_lock(&dec->stats_mtx);
        dec->stats.frames_superseded++;
        pthread_mutex_unlock(&dec->stats_mtx);
    }
    dec->latest_frame = frame;
    dec->latest_host_rx_ns = host_rx_ns;
    dec->has_new_frame = true;
    pthread_mutex_unlock(&dec->slot_mtx);
}

static void *rk_decode_worker(void *arg) {
    exd_decoder_t *dec = (exd_decoder_t *)arg;
    init_rkmpp_decoder(dec);

    while (true) {
        pthread_mutex_lock(&dec->q_mtx);
        while (dec->q_count == 0 && dec->thread_running) {
            pthread_cond_wait(&dec->q_cond, &dec->q_mtx);
        }
        if (!dec->thread_running && dec->q_count == 0) {
            pthread_mutex_unlock(&dec->q_mtx);
            break;
        }
        rk_pkt_t item = dec->q_ring[dec->q_head];
        dec->q_head = (dec->q_head + 1) % RK_PKT_QUEUE_CAP;
        dec->q_count--;
        pthread_mutex_unlock(&dec->q_mtx);

        if (item.is_reconfig) {
            free(dec->csd_buf);
            dec->csd_buf = item.data;
            dec->csd_len = item.len;
            dec->csd_pending = (dec->csd_buf && dec->csd_len > 0);
            init_rkmpp_decoder(dec);
            pthread_mutex_lock(&dec->stats_mtx);
            dec->stats.width = item.vcfg.width;
            dec->stats.height = item.vcfg.height;
            dec->stats.source_fps = item.vcfg.fps;
            pthread_mutex_unlock(&dec->stats_mtx);
            continue;
        }

        if (!dec->mpp_ctx) {
            free(item.data);
            continue;
        }

        uint8_t *merged = NULL;
        uint8_t *send_ptr = item.data;
        size_t send_len = item.len;
        if (dec->csd_buf && dec->csd_len > 0 &&
            (dec->csd_pending || (item.flags & EXD_FLAG_KEYFRAME))) {
            merged = (uint8_t *)malloc(dec->csd_len + item.len);
            if (merged) {
                memcpy(merged, dec->csd_buf, dec->csd_len);
                memcpy(merged + dec->csd_len, item.data, item.len);
                send_ptr = merged;
                send_len = dec->csd_len + item.len;
                dec->csd_pending = false;
            }
        }

        uint64_t t0 = exd_now_ns();
        MppPacket mpkt = NULL;
        mpp_packet_init(&mpkt, send_ptr, send_len);
        mpp_packet_set_pts(mpkt, (RK_S64)item.phone_ts_ns);

        if (dec->mpp_api->decode_put_packet(dec->mpp_ctx, mpkt) == MPP_OK) {
            MppFrame mfrm = NULL;
            while (dec->mpp_api->decode_get_frame(dec->mpp_ctx, &mfrm) == MPP_OK && mfrm) {
                if (mpp_frame_get_info_change(mfrm)) {
                    dec->mpp_api->control(dec->mpp_ctx, MPP_DEC_SET_INFO_CHANGE_READY, NULL);
                    mpp_frame_deinit(&mfrm);
                    continue;
                }
                if (mpp_frame_get_errinfo(mfrm) || mpp_frame_get_discard(mfrm)) {
                    mpp_frame_deinit(&mfrm);
                    continue;
                }
                double dec_ms = (double)(exd_now_ns() - t0) / 1e6;
                pthread_mutex_lock(&dec->stats_mtx);
                dec->stats.frames_decoded++;
                dec->stats.avg_decode_ms = (dec->stats.avg_decode_ms == 0.0)
                    ? dec_ms
                    : (dec->stats.avg_decode_ms * 0.9 + dec_ms * 0.1);
                dec->stats.width = mpp_frame_get_width(mfrm);
                dec->stats.height = mpp_frame_get_height(mfrm);
                pthread_mutex_unlock(&dec->stats_mtx);

                publish_rk_frame(dec, mfrm, item.host_rx_ns);
            }
        }
        mpp_packet_deinit(&mpkt);
        free(merged);
        free(item.data);
    }

    if (dec->mpp_ctx) {
        mpp_destroy(dec->mpp_ctx);
        dec->mpp_ctx = NULL;
    }
    if (dec->frm_grp) {
        mpp_buffer_group_put(dec->frm_grp);
        dec->frm_grp = NULL;
    }
    free(dec->csd_buf);
    dec->csd_buf = NULL;
    return NULL;
}

exd_decoder_t *decoder_create(const exd_config_t *cfg) {
    exd_decoder_t *dec = (exd_decoder_t *)calloc(1, sizeof(*dec));
    if (!dec) return NULL;
    if (cfg) dec->cfg = *cfg;
    dec->drm_fd = -1;

    if (init_drm_kms(dec) != 0) {
        free(dec);
        return NULL;
    }

    pthread_mutex_init(&dec->q_mtx, NULL);
    pthread_cond_init(&dec->q_cond, NULL);
    pthread_mutex_init(&dec->slot_mtx, NULL);
    pthread_mutex_init(&dec->stats_mtx, NULL);

    dec->fps_window_start_ns = exd_now_ns();
    dec->thread_running = true;
    pthread_create(&dec->decode_thread, NULL, rk_decode_worker, dec);
    return dec;
}

void decoder_destroy(exd_decoder_t *dec) {
    if (!dec) return;
    pthread_mutex_lock(&dec->q_mtx);
    dec->thread_running = false;
    pthread_cond_broadcast(&dec->q_cond);
    pthread_mutex_unlock(&dec->q_mtx);
    if (dec->decode_thread) pthread_join(dec->decode_thread, NULL);

    while (dec->q_count > 0) {
        free(dec->q_ring[dec->q_head].data);
        dec->q_head = (dec->q_head + 1) % RK_PKT_QUEUE_CAP;
        dec->q_count--;
    }
    if (dec->latest_frame) mpp_frame_deinit(&dec->latest_frame);
    if (dec->active_fb_id) drmModeRmFB(dec->drm_fd, dec->active_fb_id);
    if (dec->prev_fb_id) drmModeRmFB(dec->drm_fd, dec->prev_fb_id);
    if (dec->active_mpp_frame) mpp_frame_deinit(&dec->active_mpp_frame);
    if (dec->prev_mpp_frame) mpp_frame_deinit(&dec->prev_mpp_frame);
    if (dec->drm_fd >= 0) close(dec->drm_fd);

    pthread_mutex_destroy(&dec->q_mtx);
    pthread_cond_destroy(&dec->q_cond);
    pthread_mutex_destroy(&dec->slot_mtx);
    pthread_mutex_destroy(&dec->stats_mtx);
    free(dec);
}

int decoder_configure(exd_decoder_t *dec,
                      const exd_video_config_t *vcfg,
                      const uint8_t *csd,
                      size_t csd_len) {
    if (!dec || !vcfg) return -1;
    uint8_t *copy = NULL;
    if (csd && csd_len > 0) {
        copy = (uint8_t *)malloc(csd_len);
        if (!copy) return -ENOMEM;
        memcpy(copy, csd, csd_len);
    }
    pthread_mutex_lock(&dec->q_mtx);
    if (dec->q_count == RK_PKT_QUEUE_CAP) {
        free(dec->q_ring[dec->q_head].data);
        dec->q_head = (dec->q_head + 1) % RK_PKT_QUEUE_CAP;
        dec->q_count--;
    }
    rk_pkt_t *slot = &dec->q_ring[dec->q_tail];
    memset(slot, 0, sizeof(*slot));
    slot->is_reconfig = true;
    slot->vcfg = *vcfg;
    slot->data = copy;
    slot->len = csd_len;
    dec->q_tail = (dec->q_tail + 1) % RK_PKT_QUEUE_CAP;
    dec->q_count++;
    pthread_cond_signal(&dec->q_cond);
    pthread_mutex_unlock(&dec->q_mtx);
    return 0;
}

int decoder_submit_packet(exd_decoder_t *dec,
                          const uint8_t *data,
                          size_t len,
                          uint64_t phone_ts_ns,
                          uint64_t host_rx_ns,
                          uint16_t flags) {
    if (!dec || !data || len == 0) return -1;
    uint8_t *copy = (uint8_t *)malloc(len);
    if (!copy) return -ENOMEM;
    memcpy(copy, data, len);

    pthread_mutex_lock(&dec->stats_mtx);
    dec->stats.frames_received++;
    pthread_mutex_unlock(&dec->stats_mtx);

    pthread_mutex_lock(&dec->q_mtx);
    if (dec->q_count == RK_PKT_QUEUE_CAP) {
        free(dec->q_ring[dec->q_head].data);
        dec->q_head = (dec->q_head + 1) % RK_PKT_QUEUE_CAP;
        dec->q_count--;
    }
    rk_pkt_t *slot = &dec->q_ring[dec->q_tail];
    memset(slot, 0, sizeof(*slot));
    slot->data = copy;
    slot->len = len;
    slot->phone_ts_ns = phone_ts_ns;
    slot->host_rx_ns = host_rx_ns;
    slot->flags = flags;
    dec->q_tail = (dec->q_tail + 1) % RK_PKT_QUEUE_CAP;
    dec->q_count++;
    pthread_cond_signal(&dec->q_cond);
    pthread_mutex_unlock(&dec->q_mtx);
    return 0;
}

int decoder_present_latest(exd_decoder_t *dec) {
    if (!dec || dec->drm_fd < 0 || !dec->plane_id) return 0;

    MppFrame mfrm = NULL;
    uint64_t host_rx_ns = 0;

    pthread_mutex_lock(&dec->slot_mtx);
    if (dec->has_new_frame && dec->latest_frame) {
        mfrm = dec->latest_frame;
        dec->latest_frame = NULL;
        dec->has_new_frame = false;
        host_rx_ns = dec->latest_host_rx_ns;
    }
    pthread_mutex_unlock(&dec->slot_mtx);

    if (!mfrm) return 0;

    MppBuffer mbuf = mpp_frame_get_buffer(mfrm);
    if (!mbuf) {
        mpp_frame_deinit(&mfrm);
        return 0;
    }

    int prime_fd = mpp_buffer_get_fd(mbuf);
    uint32_t gem_handle = 0;
    if (drmPrimeFDToHandle(dec->drm_fd, prime_fd, &gem_handle) != 0) {
        mpp_frame_deinit(&mfrm);
        return 0;
    }

    uint32_t w = mpp_frame_get_width(mfrm);
    uint32_t h = mpp_frame_get_height(mfrm);
    uint32_t hor_stride = mpp_frame_get_hor_stride(mfrm);
    uint32_t ver_stride = mpp_frame_get_ver_stride(mfrm);

    uint32_t handles[4] = { gem_handle, gem_handle, 0, 0 };
    uint32_t pitches[4] = { hor_stride, hor_stride, 0, 0 };
    uint32_t offsets[4] = { 0, hor_stride * ver_stride, 0, 0 };
    uint32_t fb_id = 0;

    if (drmModeAddFB2(dec->drm_fd, w, h, DRM_FORMAT_NV12,
                      handles, pitches, offsets, &fb_id, 0) != 0) {
        mpp_frame_deinit(&mfrm);
        return 0;
    }

    /* Aspect-preserving destination rect on HDMI mode */
    uint32_t dw = dec->mode.hdisplay;
    uint32_t dh = dec->mode.vdisplay;
    uint32_t dst_w = dw, dst_h = dh, dst_x = 0, dst_y = 0;
    double mode_ar = (double)dw / (double)dh;
    double src_ar = (double)w / (double)h;
    if (src_ar > mode_ar) {
        dst_h = (uint32_t)((double)dw / src_ar);
        dst_y = (dh - dst_h) / 2;
    } else {
        dst_w = (uint32_t)((double)dh * src_ar);
        dst_x = (dw - dst_w) / 2;
    }

    drmModeSetPlane(dec->drm_fd, dec->plane_id, dec->crtc_id, fb_id, 0,
                    (int32_t)dst_x, (int32_t)dst_y, dst_w, dst_h,
                    0, 0, w << 16, h << 16);

    /* Release previous-previous framebuffer cleanly */
    if (dec->prev_fb_id) drmModeRmFB(dec->drm_fd, dec->prev_fb_id);
    if (dec->prev_mpp_frame) mpp_frame_deinit(&dec->prev_mpp_frame);
    dec->prev_fb_id = dec->active_fb_id;
    dec->prev_mpp_frame = dec->active_mpp_frame;
    dec->active_fb_id = fb_id;
    dec->active_mpp_frame = mfrm;

    uint64_t now = exd_now_ns();
    double rx_to_present = (double)(now - host_rx_ns) / 1e6;

    pthread_mutex_lock(&dec->stats_mtx);
    dec->stats.frames_presented++;
    dec->stats.avg_rx_to_present_ms = (dec->stats.avg_rx_to_present_ms == 0.0)
        ? rx_to_present
        : (dec->stats.avg_rx_to_present_ms * 0.9 + rx_to_present * 0.1);
    dec->viewport.video_x = (int)dst_x;
    dec->viewport.video_y = (int)dst_y;
    dec->viewport.video_w = (int)dst_w;
    dec->viewport.video_h = (int)dst_h;
    dec->viewport.source_w = (int)w;
    dec->viewport.source_h = (int)h;
    dec->fps_window_frames++;
    uint64_t dt = now - dec->fps_window_start_ns;
    if (dt >= 1000000000ULL) {
        dec->stats.fps = (double)dec->fps_window_frames * 1e9 / (double)dt;
        dec->fps_window_frames = 0;
        dec->fps_window_start_ns = now;
    }
    pthread_mutex_unlock(&dec->stats_mtx);
    return 1;
}

void decoder_wait_event(exd_decoder_t *dec, int timeout_ms) {
    (void)dec;
    struct timespec ts = { .tv_sec = 0, .tv_nsec = (long)(timeout_ms > 0 ? 500000L : 200000L) };
    nanosleep(&ts, NULL);
}

void decoder_toggle_fullscreen(exd_decoder_t *dec) { (void)dec; }

void decoder_get_viewport(exd_decoder_t *dec, exd_viewport_t *vp) {
    if (!dec || !vp) return;
    pthread_mutex_lock(&dec->stats_mtx);
    *vp = dec->viewport;
    pthread_mutex_unlock(&dec->stats_mtx);
}

void decoder_get_stats(exd_decoder_t *dec, exd_stats_t *stats) {
    if (!dec || !stats) return;
    pthread_mutex_lock(&dec->stats_mtx);
    *stats = dec->stats;
    pthread_mutex_unlock(&dec->stats_mtx);
}

void decoder_note_seq_gap(exd_decoder_t *dec) {
    if (!dec) return;
    pthread_mutex_lock(&dec->stats_mtx);
    dec->stats.usb_seq_gaps++;
    pthread_mutex_unlock(&dec->stats_mtx);
}

void decoder_update_title(exd_decoder_t *dec, const char *status_override) {
    (void)dec;
    if (status_override) {
        fprintf(stderr, "[DRM] %s\n", status_override);
    }
}
