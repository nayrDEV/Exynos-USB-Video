#define _POSIX_C_SOURCE 200809L

#include "receiver.h"

#include <dlfcn.h>
#include <errno.h>
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <SDL2/SDL.h>
#include <SDL2/SDL_syswm.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <drm_fourcc.h>

#include <libavcodec/avcodec.h>
#include <libavutil/avutil.h>
#include <libavutil/buffer.h>
#include <libavutil/frame.h>
#include <libavutil/hwcontext.h>
#include <libavutil/hwcontext_drm.h>
#include <libavutil/imgutils.h>
#include <libavutil/pixdesc.h>

#define PKT_QUEUE_CAP      8
#define PKT_POOL_CAP       (PKT_QUEUE_CAP + 4)
#define DMABUF_CACHE_CAP   32

/* ============================================================================
 * Minimal Runtime Wayland wp_tearing_control_v1 Client (dlopen libwayland-client)
 * Unlocks true async immediate presentation (tearing) on KWin/Sway/Hyprland
 * when SDL2 + Mesa EGL lack built-in wp_tearing_control_v1 support.
 * Zero extra link dependency; safe no-op on X11 or non-tearing compositors.
 * ============================================================================ */
struct wl_proxy;
struct wl_display;
struct wl_surface;
struct wl_registry;

struct wl_message_min {
    const char *name;
    const char *signature;
    const struct wl_interface_min **types;
};

struct wl_interface_min {
    const char *name;
    int version;
    int method_count;
    const struct wl_message_min *methods;
    int event_count;
    const struct wl_message_min *events;
};

struct wl_registry_listener_min {
    void (*global)(void *data, struct wl_registry *reg, uint32_t name,
                   const char *iface, uint32_t version);
    void (*global_remove)(void *data, struct wl_registry *reg, uint32_t name);
};

typedef int  (*pfn_wl_display_roundtrip)(struct wl_display *);
typedef int  (*pfn_wl_display_flush)(struct wl_display *);
typedef int  (*pfn_wl_proxy_add_listener)(struct wl_proxy *, void (**)(void), void *);
typedef void (*pfn_wl_proxy_destroy)(struct wl_proxy *);
typedef void (*pfn_wl_proxy_marshal)(struct wl_proxy *, uint32_t, ...);
typedef struct wl_proxy *(*pfn_wl_proxy_marshal_constructor)(
    struct wl_proxy *, uint32_t, const struct wl_interface_min *, ...);
typedef struct wl_proxy *(*pfn_wl_proxy_marshal_constructor_versioned)(
    struct wl_proxy *, uint32_t, const struct wl_interface_min *, uint32_t, ...);

typedef struct {
    void *lib_wl;
    struct wl_display *display;
    struct wl_proxy   *registry;
    struct wl_proxy   *tearing_mgr;
    struct wl_proxy   *tearing_ctrl;

    pfn_wl_display_roundtrip                    fn_roundtrip;
    pfn_wl_display_flush                        fn_flush;
    pfn_wl_proxy_add_listener                   fn_add_listener;
    pfn_wl_proxy_destroy                        fn_destroy;
    pfn_wl_proxy_marshal                        fn_marshal;
    pfn_wl_proxy_marshal_constructor            fn_marshal_ctor;
    pfn_wl_proxy_marshal_constructor_versioned  fn_marshal_ctor_ver;

    /* Per-instance interface descriptors with runtime-resolved wl_surface_interface */
    const struct wl_interface_min *types[3];
    struct wl_message_min mgr_requests[2];
    struct wl_interface_min mgr_iface;
    struct wl_message_min ctrl_requests[2];
    struct wl_interface_min ctrl_iface;
    bool active;
} wl_tearing_ctx_t;

static void wl_reg_global_cb(void *data, struct wl_registry *reg, uint32_t name,
                             const char *iface, uint32_t version) {
    wl_tearing_ctx_t *wt = (wl_tearing_ctx_t *)data;
    if (!wt || wt->tearing_mgr || !iface) return;
    if (strcmp(iface, "wp_tearing_control_manager_v1") == 0 && version >= 1u) {
        /* wl_registry::bind is opcode 0 */
        wt->tearing_mgr = wt->fn_marshal_ctor_ver(
            (struct wl_proxy *)reg, 0u, &wt->mgr_iface, 1u,
            name, wt->mgr_iface.name, 1u, NULL
        );
    }
}

static void wl_reg_global_remove_cb(void *data, struct wl_registry *reg, uint32_t name) {
    (void)data; (void)reg; (void)name;
}

static void init_wayland_tearing(wl_tearing_ctx_t *wt, SDL_Window *window) {
    memset(wt, 0, sizeof(*wt));
    SDL_SysWMinfo wm;
    SDL_VERSION(&wm.version);
    if (!SDL_GetWindowWMInfo(window, &wm) || wm.subsystem != SDL_SYSWM_WAYLAND) {
        return;
    }
    struct wl_display *dpy = (struct wl_display *)wm.info.wl.display;
    struct wl_surface *surf = (struct wl_surface *)wm.info.wl.surface;
    if (!dpy || !surf) return;

    void *lib = dlopen("libwayland-client.so.0", RTLD_LAZY | RTLD_LOCAL);
    if (!lib) return;

    const struct wl_interface_min *wl_reg_iface =
        (const struct wl_interface_min *)dlsym(lib, "wl_registry_interface");
    const struct wl_interface_min *wl_surf_iface =
        (const struct wl_interface_min *)dlsym(lib, "wl_surface_interface");

    /* Load via memcpy to satisfy strict ISO C11 -Wpedantic & -Wstrict-aliasing */
    void *sym = NULL;
    sym = dlsym(lib, "wl_display_roundtrip");               memcpy(&wt->fn_roundtrip, &sym, sizeof(sym));
    sym = dlsym(lib, "wl_display_flush");                   memcpy(&wt->fn_flush, &sym, sizeof(sym));
    sym = dlsym(lib, "wl_proxy_add_listener");              memcpy(&wt->fn_add_listener, &sym, sizeof(sym));
    sym = dlsym(lib, "wl_proxy_destroy");                   memcpy(&wt->fn_destroy, &sym, sizeof(sym));
    sym = dlsym(lib, "wl_proxy_marshal");                   memcpy(&wt->fn_marshal, &sym, sizeof(sym));
    sym = dlsym(lib, "wl_proxy_marshal_constructor");       memcpy(&wt->fn_marshal_ctor, &sym, sizeof(sym));
    sym = dlsym(lib, "wl_proxy_marshal_constructor_versioned"); memcpy(&wt->fn_marshal_ctor_ver, &sym, sizeof(sym));

    if (!wl_reg_iface || !wl_surf_iface || !wt->fn_roundtrip || !wt->fn_flush ||
        !wt->fn_add_listener || !wt->fn_destroy || !wt->fn_marshal ||
        !wt->fn_marshal_ctor || !wt->fn_marshal_ctor_ver) {
        dlclose(lib);
        memset(wt, 0, sizeof(*wt));
        return;
    }

    wt->lib_wl = lib;
    wt->display = dpy;

    /* Exact wire descriptors from wayland-protocols tearing-control-v1.xml */
    wt->types[0] = NULL;
    wt->types[1] = &wt->ctrl_iface;
    wt->types[2] = wl_surf_iface;

    wt->mgr_requests[0].name = "destroy";
    wt->mgr_requests[0].signature = "";
    wt->mgr_requests[0].types = &wt->types[0];
    wt->mgr_requests[1].name = "get_tearing_control";
    wt->mgr_requests[1].signature = "no";
    wt->mgr_requests[1].types = &wt->types[1];

    wt->mgr_iface.name = "wp_tearing_control_manager_v1";
    wt->mgr_iface.version = 1;
    wt->mgr_iface.method_count = 2;
    wt->mgr_iface.methods = wt->mgr_requests;
    wt->mgr_iface.event_count = 0;
    wt->mgr_iface.events = NULL;

    wt->ctrl_requests[0].name = "set_presentation_hint";
    wt->ctrl_requests[0].signature = "u";
    wt->ctrl_requests[0].types = &wt->types[0];
    wt->ctrl_requests[1].name = "destroy";
    wt->ctrl_requests[1].signature = "";
    wt->ctrl_requests[1].types = &wt->types[0];

    wt->ctrl_iface.name = "wp_tearing_control_v1";
    wt->ctrl_iface.version = 1;
    wt->ctrl_iface.method_count = 2;
    wt->ctrl_iface.methods = wt->ctrl_requests;
    wt->ctrl_iface.event_count = 0;
    wt->ctrl_iface.events = NULL;

    /* wl_display::get_registry is opcode 1 */
    wt->registry = wt->fn_marshal_ctor((struct wl_proxy *)dpy, 1u, wl_reg_iface, NULL);
    if (!wt->registry) {
        dlclose(lib);
        memset(wt, 0, sizeof(*wt));
        return;
    }

    static const struct wl_registry_listener_min reg_listener = {
        .global = wl_reg_global_cb,
        .global_remove = wl_reg_global_remove_cb,
    };
    wt->fn_add_listener(wt->registry, (void (**)(void))(uintptr_t)&reg_listener, wt);
    wt->fn_roundtrip(dpy);

    if (wt->tearing_mgr) {
        /* wp_tearing_control_manager_v1::get_tearing_control is opcode 1 */
        wt->tearing_ctrl = wt->fn_marshal_ctor(
            wt->tearing_mgr, 1u, &wt->ctrl_iface, NULL, surf
        );
        if (wt->tearing_ctrl) {
            /* wp_tearing_control_v1::set_presentation_hint(ASYNC=1) is opcode 0 */
            wt->fn_marshal(wt->tearing_ctrl, 0u, 1u);
            wt->fn_flush(dpy);
            wt->active = true;
            fprintf(stderr, "[WL] Wayland wp_tearing_control_v1 ACTIVE (ASYNC immediate scanout)\n");
        }
    }
}

static void cleanup_wayland_tearing(wl_tearing_ctx_t *wt) {
    if (!wt || !wt->lib_wl) return;
    if (wt->tearing_ctrl) {
        /* wp_tearing_control_v1::destroy is opcode 1 */
        wt->fn_marshal(wt->tearing_ctrl, 1u);
        wt->fn_destroy(wt->tearing_ctrl);
        wt->tearing_ctrl = NULL;
    }
    if (wt->tearing_mgr) {
        /* wp_tearing_control_manager_v1::destroy is opcode 0 */
        wt->fn_marshal(wt->tearing_mgr, 0u);
        wt->fn_destroy(wt->tearing_mgr);
        wt->tearing_mgr = NULL;
    }
    if (wt->registry) {
        wt->fn_destroy(wt->registry);
        wt->registry = NULL;
    }
    if (wt->display && wt->fn_flush) {
        wt->fn_flush(wt->display);
    }
    dlclose(wt->lib_wl);
    memset(wt, 0, sizeof(*wt));
}

/* ============================================================================
 * Zero-Alloc Pooled Video Packet Ring & VA-API EGLImage Cache Structs
 * ============================================================================ */
typedef struct {
    AVBufferRef *buf_ref;
    size_t       cap;
} pkt_pool_slot_t;

typedef struct {
    int                slot_idx;   /* >= 0 for pooled video frame; -1 for reconfig/CSD */
    uint8_t           *reconfig_csd;
    size_t             len;
    uint64_t           phone_ts_ns;
    uint64_t           host_rx_ns;
    uint16_t           flags;
    bool               is_reconfig;
    exd_video_config_t vcfg;
} queued_pkt_t;

typedef struct {
    uintptr_t   surface_id;
    int         width;
    int         height;
    bool        in_use;
    bool        is_ext;
    EGLImageKHR imgs[2];
    GLuint      tex[2];
    uint64_t    last_used;
} dmabuf_cache_entry_t;

struct exd_decoder {
    exd_config_t cfg;

    /* SDL2 + EGL/GLES3 display objects (main thread only) */
    SDL_Window   *window;
    SDL_GLContext gl_ctx;
    EGLDisplay    egl_dpy;
    PFNEGLCREATEIMAGEKHRPROC               fn_eglCreateImageKHR;
    PFNEGLDESTROYIMAGEKHRPROC              fn_eglDestroyImageKHR;
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC    fn_glEGLImageTargetTexture2DOES;
    wl_tearing_ctx_t wl_tearing;

    bool   gl_ready;
    bool   dmabuf_supported;
    bool   dmabuf_failed_once;
    bool   is_fullscreen;
    uint32_t wake_event_type;

    GLuint prog_nv12;
    GLuint prog_ext;
    GLuint vao;
    GLuint tex_y;
    GLuint tex_uv;
    GLuint tex_ext;
    int    sw_tex_w;
    int    sw_tex_h;

    /* Persistent VASurfaceID -> EGLImage + GLuint cache (eliminates 240 ioctl/s!) */
    dmabuf_cache_entry_t dmabuf_cache[DMABUF_CACHE_CAP];
    void                *dmabuf_cache_hfc;
    int                  dmabuf_cache_w;
    int                  dmabuf_cache_h;
    uint64_t             dmabuf_lru_tick;

    /* Viewport (protected by stats_mtx) */
    exd_viewport_t viewport;

    /* FFmpeg VA-API decoder (decode thread only) */
    const AVCodec  *codec;
    AVCodecContext *codec_ctx;
    AVBufferRef    *hw_device_ctx;
    bool            hw_decode_active;
    uint8_t        *csd_buf;
    size_t          csd_len;
    bool            csd_pending;
    uint8_t        *merge_buf;
    size_t          merge_cap;

    /* Zero-alloc packet pool & ring (USB thread -> Decode thread) */
    pthread_mutex_t q_mtx;
    pthread_cond_t  q_cond;
    pkt_pool_slot_t pool[PKT_POOL_CAP];
    int             free_stack[PKT_POOL_CAP];
    int             free_top;
    queued_pkt_t    q_ring[PKT_QUEUE_CAP];
    int             q_head;
    int             q_tail;
    int             q_count;
    bool            thread_running;
    pthread_t       decode_thread;

    /* Strict depth-1 latest decoded frame slot (Decode thread -> Main thread) */
    pthread_mutex_t slot_mtx;
    AVFrame        *latest_frame;
    uint64_t        latest_host_rx_ns;
    bool            has_new_frame;

    /* Telemetry (protected by stats_mtx) */
    pthread_mutex_t stats_mtx;
    exd_stats_t     stats;
    exd_fps_meter_t fps_meter;
    uint64_t        last_title_update_ns;
};

/* ============================================================================
 * GLES 3.0 Shaders (NV12 2-plane zero-copy & SW upload + External OES)
 * ============================================================================ */
static const char *kVertShader =
    "#version 300 es\n"
    "out vec2 v_uv;\n"
    "void main() {\n"
    "    vec2 pos[4] = vec2[4](\n"
    "        vec2(-1.0,  1.0),\n"
    "        vec2(-1.0, -1.0),\n"
    "        vec2( 1.0,  1.0),\n"
    "        vec2( 1.0, -1.0)\n"
    "    );\n"
    "    vec2 uv[4] = vec2[4](\n"
    "        vec2(0.0, 0.0),\n"
    "        vec2(0.0, 1.0),\n"
    "        vec2(1.0, 0.0),\n"
    "        vec2(1.0, 1.0)\n"
    "    );\n"
    "    gl_Position = vec4(pos[gl_VertexID], 0.0, 1.0);\n"
    "    v_uv = uv[gl_VertexID];\n"
    "}\n";

/* Limited-range BT.709 NV12 -> RGB conversion */
static const char *kFragShaderNv12 =
    "#version 300 es\n"
    "precision mediump float;\n"
    "in vec2 v_uv;\n"
    "uniform sampler2D u_tex_y;\n"
    "uniform sampler2D u_tex_uv;\n"
    "out vec4 frag_color;\n"
    "void main() {\n"
    "    float y = texture(u_tex_y, v_uv).r;\n"
    "    vec2 uv = texture(u_tex_uv, v_uv).rg - vec2(0.5, 0.5);\n"
    "    float y_scaled = (y - 0.0627451) * 1.1643835;\n"
    "    float r = y_scaled + 1.792741 * uv.y;\n"
    "    float g = y_scaled - 0.213249 * uv.x - 0.532909 * uv.y;\n"
    "    float b = y_scaled + 2.112402 * uv.x;\n"
    "    frag_color = vec4(clamp(vec3(r, g, b), 0.0, 1.0), 1.0);\n"
    "}\n";

static const char *kFragShaderExt =
    "#version 300 es\n"
    "#extension GL_OES_EGL_image_external_essl3 : require\n"
    "precision mediump float;\n"
    "in vec2 v_uv;\n"
    "uniform samplerExternalOES u_tex_ext;\n"
    "out vec4 frag_color;\n"
    "void main() {\n"
    "    frag_color = texture(u_tex_ext, v_uv);\n"
    "}\n";

static GLuint compile_shader(GLenum type, const char *src) {
    GLuint sh = glCreateShader(type);
    glShaderSource(sh, 1, &src, NULL);
    glCompileShader(sh);
    GLint ok = 0;
    glGetShaderiv(sh, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512];
        glGetShaderInfoLog(sh, sizeof(log), NULL, log);
        fprintf(stderr, "[GL] Shader compile error: %s\n", log);
        glDeleteShader(sh);
        return 0;
    }
    return sh;
}

static GLuint link_program(const char *vs_src, const char *fs_src) {
    GLuint vs = compile_shader(GL_VERTEX_SHADER, vs_src);
    GLuint fs = compile_shader(GL_FRAGMENT_SHADER, fs_src);
    if (!vs || !fs) {
        if (vs) glDeleteShader(vs);
        if (fs) glDeleteShader(fs);
        return 0;
    }
    GLuint prog = glCreateProgram();
    glAttachShader(prog, vs);
    glAttachShader(prog, fs);
    glLinkProgram(prog);
    glDeleteShader(vs);
    glDeleteShader(fs);

    GLint ok = 0;
    glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[512];
        glGetProgramInfoLog(prog, sizeof(log), NULL, log);
        fprintf(stderr, "[GL] Program link error: %s\n", log);
        glDeleteProgram(prog);
        return 0;
    }
    return prog;
}

static void dmabuf_cache_destroy_entry(exd_decoder_t *dec, dmabuf_cache_entry_t *e) {
    if (!e || !e->in_use) return;
    for (int i = 0; i < 2; i++) {
        if (e->tex[i] != 0) {
            glDeleteTextures(1, &e->tex[i]);
            e->tex[i] = 0;
        }
        if (e->imgs[i] != EGL_NO_IMAGE_KHR && e->imgs[i] != NULL && dec->fn_eglDestroyImageKHR) {
            dec->fn_eglDestroyImageKHR(dec->egl_dpy, e->imgs[i]);
            e->imgs[i] = EGL_NO_IMAGE_KHR;
        }
    }
    e->in_use = false;
    e->surface_id = 0;
}

static void dmabuf_cache_clear(exd_decoder_t *dec) {
    for (int i = 0; i < DMABUF_CACHE_CAP; i++) {
        dmabuf_cache_destroy_entry(dec, &dec->dmabuf_cache[i]);
    }
    dec->dmabuf_cache_hfc = NULL;
    dec->dmabuf_cache_w = 0;
    dec->dmabuf_cache_h = 0;
}

static bool init_gl_pipeline(exd_decoder_t *dec) {
    dec->prog_nv12 = link_program(kVertShader, kFragShaderNv12);
    if (!dec->prog_nv12) {
        return false;
    }
    glUseProgram(dec->prog_nv12);
    glUniform1i(glGetUniformLocation(dec->prog_nv12, "u_tex_y"), 0);
    glUniform1i(glGetUniformLocation(dec->prog_nv12, "u_tex_uv"), 1);

    /* Optional external OES shader for single-plane DMA-BUF NV12 */
    dec->prog_ext = link_program(kVertShader, kFragShaderExt);
    if (dec->prog_ext) {
        glUseProgram(dec->prog_ext);
        glUniform1i(glGetUniformLocation(dec->prog_ext, "u_tex_ext"), 0);
    }

    glGenVertexArrays(1, &dec->vao);
    glGenTextures(1, &dec->tex_y);
    glGenTextures(1, &dec->tex_uv);
    glGenTextures(1, &dec->tex_ext);

    GLuint tex2d[2] = { dec->tex_y, dec->tex_uv };
    for (int i = 0; i < 2; i++) {
        glBindTexture(GL_TEXTURE_2D, tex2d[i]);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }

    glBindTexture(GL_TEXTURE_EXTERNAL_OES, dec->tex_ext);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

    /* Probe EGL DMA-BUF import extension for zero-copy VA-API -> GLES */
    dec->egl_dpy = eglGetCurrentDisplay();
    if (dec->egl_dpy != EGL_NO_DISPLAY) {
        const char *exts = eglQueryString(dec->egl_dpy, EGL_EXTENSIONS);
        if (exts && strstr(exts, "EGL_EXT_image_dma_buf_import")) {
            dec->fn_eglCreateImageKHR =
                (PFNEGLCREATEIMAGEKHRPROC)eglGetProcAddress("eglCreateImageKHR");
            dec->fn_eglDestroyImageKHR =
                (PFNEGLDESTROYIMAGEKHRPROC)eglGetProcAddress("eglDestroyImageKHR");
            dec->fn_glEGLImageTargetTexture2DOES =
                (PFNGLEGLIMAGETARGETTEXTURE2DOESPROC)eglGetProcAddress("glEGLImageTargetTexture2DOES");
            if (dec->fn_eglCreateImageKHR &&
                dec->fn_eglDestroyImageKHR &&
                dec->fn_glEGLImageTargetTexture2DOES) {
                dec->dmabuf_supported = true;
            }
        }
    }

    fprintf(stderr, "[GL] Renderer: %s | Zero-copy EGL DMA-BUF (cached): %s\n",
            (const char *)glGetString(GL_RENDERER),
            dec->dmabuf_supported ? "ENABLED" : "unavailable (using NV12 texture upload)");
    dec->gl_ready = true;
    return true;
}

/* ============================================================================
 * FFmpeg VA-API Decoder Lifecycle (Decode Thread)
 * ============================================================================ */
static enum AVPixelFormat get_vaapi_format(AVCodecContext *ctx, const enum AVPixelFormat *pix_fmts) {
    (void)ctx;
    for (const enum AVPixelFormat *p = pix_fmts; *p != AV_PIX_FMT_NONE; p++) {
        if (*p == AV_PIX_FMT_VAAPI) {
            return AV_PIX_FMT_VAAPI;
        }
    }
    fprintf(stderr, "[VA-API] Hardware pixel format not offered; falling back to software\n");
    return pix_fmts[0];
}

static void close_ffmpeg_decoder(exd_decoder_t *dec) {
    if (dec->codec_ctx) {
        avcodec_free_context(&dec->codec_ctx);
    }
}

static int open_ffmpeg_decoder(exd_decoder_t *dec) {
    close_ffmpeg_decoder(dec);

    if (!dec->codec) {
        dec->codec = avcodec_find_decoder(AV_CODEC_ID_HEVC);
        if (!dec->codec) {
            fprintf(stderr, "[VA-API] FFmpeg HEVC decoder not found!\n");
            return -1;
        }
    }

    dec->codec_ctx = avcodec_alloc_context3(dec->codec);
    if (!dec->codec_ctx) {
        return -1;
    }

    /* Ultra-low-latency settings: single-thread HW decode prevents frame-reordering delay */
    dec->codec_ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
    dec->codec_ctx->flags2 |= AV_CODEC_FLAG2_FAST;
    dec->codec_ctx->thread_count = 1;

    dec->hw_decode_active = false;
    if (!dec->cfg.force_sw_decode) {
        if (!dec->hw_device_ctx) {
            const char *dev_path = dec->cfg.vaapi_device ? dec->cfg.vaapi_device : "/dev/dri/renderD128";
            int rc = av_hwdevice_ctx_create(&dec->hw_device_ctx, AV_HWDEVICE_TYPE_VAAPI,
                                            dev_path, NULL, 0);
            if (rc < 0) {
                rc = av_hwdevice_ctx_create(&dec->hw_device_ctx, AV_HWDEVICE_TYPE_VAAPI,
                                            NULL, NULL, 0);
            }
            if (rc < 0) {
                char errbuf[128];
                av_strerror(rc, errbuf, sizeof(errbuf));
                fprintf(stderr, "[VA-API] Warning: VA-API init failed (%s); falling back to CPU HEVC\n",
                        errbuf);
            }
        }
        if (dec->hw_device_ctx) {
            dec->codec_ctx->hw_device_ctx = av_buffer_ref(dec->hw_device_ctx);
            dec->codec_ctx->get_format = get_vaapi_format;
            dec->hw_decode_active = true;
        }
    }

    if (!dec->hw_decode_active) {
        dec->codec_ctx->thread_count = 4;
        dec->codec_ctx->thread_type = FF_THREAD_SLICE;
    }

    AVDictionary *opts = NULL;
    av_dict_set(&opts, "flags", "low_delay", 0);
    int rc = avcodec_open2(dec->codec_ctx, dec->codec, &opts);
    av_dict_free(&opts);
    if (rc < 0) {
        char errbuf[128];
        av_strerror(rc, errbuf, sizeof(errbuf));
        fprintf(stderr, "[VA-API] avcodec_open2 failed: %s\n", errbuf);
        close_ffmpeg_decoder(dec);
        return rc;
    }

    pthread_mutex_lock(&dec->stats_mtx);
    dec->stats.using_hw_decode = dec->hw_decode_active;
    pthread_mutex_unlock(&dec->stats_mtx);

    fprintf(stderr, "[DEC] Opened HEVC decoder (%s)\n",
            dec->hw_decode_active ? "VA-API Hardware (Low-Delay)" : "CPU Software Slice-Thread");
    return 0;
}

static void publish_latest_frame(exd_decoder_t *dec,
                                 AVFrame *frame,
                                 uint64_t host_rx_ns) {
    pthread_mutex_lock(&dec->slot_mtx);
    if (dec->has_new_frame && dec->latest_frame) {
        av_frame_free(&dec->latest_frame);
        pthread_mutex_lock(&dec->stats_mtx);
        dec->stats.frames_superseded++;
        pthread_mutex_unlock(&dec->stats_mtx);
    }
    dec->latest_frame = frame;
    dec->latest_host_rx_ns = host_rx_ns;
    dec->has_new_frame = true;
    pthread_mutex_unlock(&dec->slot_mtx);

    /* Wake main render loop immediately (0ms polling delay) */
    if (dec->wake_event_type != (uint32_t)-1) {
        SDL_Event wake;
        memset(&wake, 0, sizeof(wake));
        wake.type = dec->wake_event_type;
        SDL_PushEvent(&wake);
    }
}

static void release_pool_slot(exd_decoder_t *dec, int slot_idx) {
    if (slot_idx < 0 || slot_idx >= PKT_POOL_CAP) return;
    pthread_mutex_lock(&dec->q_mtx);
    if (dec->free_top < PKT_POOL_CAP) {
        dec->free_stack[dec->free_top++] = slot_idx;
    }
    pthread_mutex_unlock(&dec->q_mtx);
}

static void *decode_worker_main(void *arg) {
    exd_decoder_t *dec = (exd_decoder_t *)arg;
    AVPacket *pkt = av_packet_alloc();
    if (!pkt) {
        return NULL;
    }

    open_ffmpeg_decoder(dec);

    while (true) {
        pthread_mutex_lock(&dec->q_mtx);
        while (dec->q_count == 0 && dec->thread_running) {
            pthread_cond_wait(&dec->q_cond, &dec->q_mtx);
        }
        if (!dec->thread_running && dec->q_count == 0) {
            pthread_mutex_unlock(&dec->q_mtx);
            break;
        }

        queued_pkt_t item = dec->q_ring[dec->q_head];
        dec->q_head = (dec->q_head + 1) % PKT_QUEUE_CAP;
        dec->q_count--;
        pthread_mutex_unlock(&dec->q_mtx);

        if (item.is_reconfig) {
            free(dec->csd_buf);
            dec->csd_buf = item.reconfig_csd;
            dec->csd_len = item.len;
            dec->csd_pending = (dec->csd_buf && dec->csd_len > 0);
            open_ffmpeg_decoder(dec);

            pthread_mutex_lock(&dec->stats_mtx);
            dec->stats.width = item.vcfg.width;
            dec->stats.height = item.vcfg.height;
            dec->stats.source_fps = item.vcfg.fps;
            exd_fps_meter_reset(&dec->fps_meter);
            pthread_mutex_unlock(&dec->stats_mtx);

            fprintf(stderr, "[DEC] Native mirror stream configured: %ux%u @ %uHz (rot=%u, %.1f Mbps)\n",
                    item.vcfg.width, item.vcfg.height, item.vcfg.fps,
                    item.vcfg.rotation, (double)item.vcfg.bitrate_bps / 1e6);
            continue;
        }

        if (item.slot_idx < 0 || item.slot_idx >= PKT_POOL_CAP) {
            continue;
        }
        pkt_pool_slot_t *slot = &dec->pool[item.slot_idx];

        if (!dec->codec_ctx && open_ffmpeg_decoder(dec) != 0) {
            release_pool_slot(dec, item.slot_idx);
            continue;
        }

        const uint8_t *raw_data = slot->buf_ref ? slot->buf_ref->data : NULL;
        if (!raw_data || item.len == 0) {
            release_pool_slot(dec, item.slot_idx);
            continue;
        }

        /*
         * Only prepend cached CSD if encoder did NOT already prepend VPS/SPS/PPS inline.
         * Saves malloc + 2x memcpy on 100% of Android Exynos MFC IDR keyframes!
         */
        bool need_csd = (dec->csd_buf && dec->csd_len > 0 &&
                         (dec->csd_pending || (item.flags & EXD_FLAG_KEYFRAME)) &&
                         !exd_hevc_has_vps(raw_data, item.len));

        uint64_t t0 = exd_now_ns();
        av_packet_unref(pkt);
        int pkt_ready = -1;

        if (need_csd) {
            size_t total_len = dec->csd_len + item.len;
            if (dec->merge_cap < total_len) {
                size_t nc = (total_len + 65535u) & ~65535u;
                uint8_t *nb = (uint8_t *)realloc(dec->merge_buf, nc);
                if (nb) {
                    dec->merge_buf = nb;
                    dec->merge_cap = nc;
                }
            }
            if (dec->merge_buf && dec->merge_cap >= total_len &&
                av_new_packet(pkt, (int)total_len) == 0) {
                memcpy(pkt->data, dec->csd_buf, dec->csd_len);
                memcpy(pkt->data + dec->csd_len, raw_data, item.len);
                dec->csd_pending = false;
                pkt_ready = 0;
            }
        } else {
            /* ZERO-COPY / ZERO-ALLOC fast path: attach pooled AVBufferRef directly to AVPacket! */
            pkt->buf = av_buffer_ref(slot->buf_ref);
            if (pkt->buf) {
                pkt->data = slot->buf_ref->data;
                pkt->size = (int)item.len;
                dec->csd_pending = false;
                pkt_ready = 0;
            }
        }

        if (pkt_ready == 0) {
            pkt->pts = (int64_t)item.phone_ts_ns;
            int rc = avcodec_send_packet(dec->codec_ctx, pkt);
            if (rc == 0) {
                while (true) {
                    AVFrame *frame = av_frame_alloc();
                    if (!frame) break;
                    int rcv = avcodec_receive_frame(dec->codec_ctx, frame);
                    if (rcv == 0) {
                        double dec_ms = (double)(exd_now_ns() - t0) / 1e6;
                        pthread_mutex_lock(&dec->stats_mtx);
                        dec->stats.frames_decoded++;
                        dec->stats.avg_decode_ms = (dec->stats.avg_decode_ms == 0.0)
                            ? dec_ms
                            : (dec->stats.avg_decode_ms * 0.9 + dec_ms * 0.1);
                        if (frame->width > 0 && frame->height > 0) {
                            dec->stats.width = (uint32_t)frame->width;
                            dec->stats.height = (uint32_t)frame->height;
                        }
                        pthread_mutex_unlock(&dec->stats_mtx);

                        publish_latest_frame(dec, frame, item.host_rx_ns);
                    } else {
                        av_frame_free(&frame);
                        break;
                    }
                }
            } else if (dec->cfg.verbose) {
                char errbuf[128];
                av_strerror(rc, errbuf, sizeof(errbuf));
                fprintf(stderr, "[DEC] avcodec_send_packet warning: %s\n", errbuf);
            }
            av_packet_unref(pkt);
        }

        release_pool_slot(dec, item.slot_idx);
    }

    av_packet_free(&pkt);
    close_ffmpeg_decoder(dec);
    free(dec->csd_buf);
    dec->csd_buf = NULL;
    free(dec->merge_buf);
    dec->merge_buf = NULL;
    dec->merge_cap = 0;
    return NULL;
}

/* ============================================================================
 * Rendering Helpers (Main Thread: Cached Zero-Copy EGL DMA-BUF + NV12 Fallback)
 * ============================================================================ */
static bool compute_aspect_viewport(exd_decoder_t *dec,
                                    int draw_w, int draw_h,
                                    int win_w, int win_h,
                                    int src_w, int src_h) {
    if (draw_w <= 0 || draw_h <= 0 || win_w <= 0 || win_h <= 0 || src_w <= 0 || src_h <= 0) {
        return false;
    }

    double draw_ar = (double)draw_w / (double)draw_h;
    double src_ar = (double)src_w / (double)src_h;
    int vx = 0, vy = 0, vw = draw_w, vh = draw_h;

    if (src_ar > draw_ar) {
        vw = draw_w;
        vh = (int)llround((double)draw_w / src_ar);
        vy = (draw_h - vh) / 2;
    } else {
        vh = draw_h;
        vw = (int)llround((double)draw_h * src_ar);
        vx = (draw_w - vw) / 2;
    }

    bool fills_entire = (vx == 0 && vy == 0 && vw == draw_w && vh == draw_h);
    if (!fills_entire) {
        glViewport(0, 0, draw_w, draw_h);
        glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT);
    }
    glViewport(vx, draw_h - vy - vh, vw, vh);

    double sx = (double)win_w / (double)draw_w;
    double sy = (double)win_h / (double)draw_h;

    pthread_mutex_lock(&dec->stats_mtx);
    dec->viewport.video_x = (int)llround((double)vx * sx);
    dec->viewport.video_y = (int)llround((double)vy * sy);
    dec->viewport.video_w = (int)llround((double)vw * sx);
    dec->viewport.video_h = (int)llround((double)vh * sy);
    dec->viewport.source_w = src_w;
    dec->viewport.source_h = src_h;
    pthread_mutex_unlock(&dec->stats_mtx);
    return fills_entire;
}

static void draw_cached_dmabuf(exd_decoder_t *dec, const dmabuf_cache_entry_t *e) {
    if (e->is_ext) {
        glUseProgram(dec->prog_ext);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, e->tex[0]);
    } else {
        glUseProgram(dec->prog_nv12);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, e->tex[0]);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, e->tex[1]);
    }
    glBindVertexArray(dec->vao);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

static bool render_vaapi_dmabuf(exd_decoder_t *dec, const AVFrame *va_frame) {
    if (!dec->dmabuf_supported || dec->dmabuf_failed_once) {
        return false;
    }

    uintptr_t surface_id = (uintptr_t)va_frame->data[3];
    void *hfc = va_frame->hw_frames_ctx ? (void *)va_frame->hw_frames_ctx->data : NULL;

    /* Invalidate EGLImage cache cleanly whenever VA-API surface pool or resolution changes */
    if (hfc != dec->dmabuf_cache_hfc ||
        va_frame->width != dec->dmabuf_cache_w ||
        va_frame->height != dec->dmabuf_cache_h) {
        dmabuf_cache_clear(dec);
        dec->dmabuf_cache_hfc = hfc;
        dec->dmabuf_cache_w = va_frame->width;
        dec->dmabuf_cache_h = va_frame->height;
    }

    dec->dmabuf_lru_tick++;

    /* Fast path: cache hit on recycled VASurfaceID (99.9%+ of frames -> ZERO ioctls/EGLImage churn!) */
    if (surface_id != 0) {
        for (int i = 0; i < DMABUF_CACHE_CAP; i++) {
            dmabuf_cache_entry_t *e = &dec->dmabuf_cache[i];
            if (e->in_use && e->surface_id == surface_id) {
                e->last_used = dec->dmabuf_lru_tick;
                draw_cached_dmabuf(dec, e);
                return true;
            }
        }
    }

    /* Cache miss (first encounter of this VASurfaceID): export DRM_PRIME & bind once */
    AVFrame *drm_frame = av_frame_alloc();
    if (!drm_frame) {
        return false;
    }
    drm_frame->format = AV_PIX_FMT_DRM_PRIME;

    int rc = av_hwframe_map(drm_frame, va_frame, AV_HWFRAME_MAP_READ);
    if (rc != 0) {
        av_frame_free(&drm_frame);
        dec->dmabuf_failed_once = true;
        fprintf(stderr, "[GL] VA-API -> DRM_PRIME map unsupported (%d); switching to NV12 upload\n", rc);
        return false;
    }

    const AVDRMFrameDescriptor *desc = (const AVDRMFrameDescriptor *)drm_frame->data[0];
    if (!desc || desc->nb_layers < 1 || desc->nb_objects < 1) {
        av_frame_free(&drm_frame);
        return false;
    }

    /* Find free cache slot or evict least-recently-used */
    int target_idx = -1;
    uint64_t oldest = UINT64_MAX;
    for (int i = 0; i < DMABUF_CACHE_CAP; i++) {
        if (!dec->dmabuf_cache[i].in_use) {
            target_idx = i;
            break;
        }
        if (dec->dmabuf_cache[i].last_used < oldest) {
            oldest = dec->dmabuf_cache[i].last_used;
            target_idx = i;
        }
    }
    dmabuf_cache_entry_t *slot = &dec->dmabuf_cache[target_idx];
    dmabuf_cache_destroy_entry(dec, slot);

    bool ok = false;

    /* Path A: 2 separate DRM layers (R8 Y-plane + GR88 UV-plane, AMD Radeon VA-API) */
    if (desc->nb_layers >= 2) {
        EGLImageKHR imgs[2] = { EGL_NO_IMAGE_KHR, EGL_NO_IMAGE_KHR };
        bool pair_ok = true;
        for (int i = 0; i < 2; i++) {
            const AVDRMLayerDescriptor *layer = &desc->layers[i];
            const AVDRMPlaneDescriptor *plane = &layer->planes[0];
            const AVDRMObjectDescriptor *obj = &desc->objects[plane->object_index];
            int w = (i == 0) ? va_frame->width : (va_frame->width + 1) / 2;
            int h = (i == 0) ? va_frame->height : (va_frame->height + 1) / 2;

            EGLint attrs[24];
            int k = 0;
            attrs[k++] = EGL_WIDTH;  attrs[k++] = w;
            attrs[k++] = EGL_HEIGHT; attrs[k++] = h;
            attrs[k++] = EGL_LINUX_DRM_FOURCC_EXT; attrs[k++] = (EGLint)layer->format;
            attrs[k++] = EGL_DMA_BUF_PLANE0_FD_EXT; attrs[k++] = obj->fd;
            attrs[k++] = EGL_DMA_BUF_PLANE0_OFFSET_EXT; attrs[k++] = (EGLint)plane->offset;
            attrs[k++] = EGL_DMA_BUF_PLANE0_PITCH_EXT; attrs[k++] = (EGLint)plane->pitch;
            if (obj->format_modifier != DRM_FORMAT_MOD_INVALID) {
                attrs[k++] = EGL_DMA_BUF_PLANE0_MODIFIER_LO_EXT;
                attrs[k++] = (EGLint)(obj->format_modifier & 0xFFFFFFFFu);
                attrs[k++] = EGL_DMA_BUF_PLANE0_MODIFIER_HI_EXT;
                attrs[k++] = (EGLint)(obj->format_modifier >> 32);
            }
            attrs[k++] = EGL_NONE;

            imgs[i] = dec->fn_eglCreateImageKHR(
                dec->egl_dpy, EGL_NO_CONTEXT, EGL_LINUX_DMA_BUF_EXT, NULL, attrs
            );
            if (imgs[i] == EGL_NO_IMAGE_KHR) {
                pair_ok = false;
                break;
            }
        }

        if (pair_ok) {
            GLuint texs[2] = { 0, 0 };
            glGenTextures(2, texs);
            for (int i = 0; i < 2; i++) {
                glBindTexture(GL_TEXTURE_2D, texs[i]);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                dec->fn_glEGLImageTargetTexture2DOES(GL_TEXTURE_2D, imgs[i]);
            }
            slot->surface_id = surface_id;
            slot->width = va_frame->width;
            slot->height = va_frame->height;
            slot->is_ext = false;
            slot->imgs[0] = imgs[0];
            slot->imgs[1] = imgs[1];
            slot->tex[0] = texs[0];
            slot->tex[1] = texs[1];
            slot->last_used = dec->dmabuf_lru_tick;
            slot->in_use = true;
            ok = true;
        } else {
            for (int i = 0; i < 2; i++) {
                if (imgs[i] != EGL_NO_IMAGE_KHR) {
                    dec->fn_eglDestroyImageKHR(dec->egl_dpy, imgs[i]);
                }
            }
        }
    }
    /* Path B: Single NV12 multi-plane layer imported as GL_TEXTURE_EXTERNAL_OES */
    else if (desc->nb_layers == 1 && desc->layers[0].nb_planes >= 2 && dec->prog_ext != 0) {
        const AVDRMLayerDescriptor *layer = &desc->layers[0];
        const AVDRMPlaneDescriptor *p0 = &layer->planes[0];
        const AVDRMPlaneDescriptor *p1 = &layer->planes[1];
        const AVDRMObjectDescriptor *o0 = &desc->objects[p0->object_index];
        const AVDRMObjectDescriptor *o1 = &desc->objects[p1->object_index];

        EGLint attrs[32];
        int k = 0;
        attrs[k++] = EGL_WIDTH;  attrs[k++] = va_frame->width;
        attrs[k++] = EGL_HEIGHT; attrs[k++] = va_frame->height;
        attrs[k++] = EGL_LINUX_DRM_FOURCC_EXT; attrs[k++] = (EGLint)layer->format;
        attrs[k++] = EGL_DMA_BUF_PLANE0_FD_EXT; attrs[k++] = o0->fd;
        attrs[k++] = EGL_DMA_BUF_PLANE0_OFFSET_EXT; attrs[k++] = (EGLint)p0->offset;
        attrs[k++] = EGL_DMA_BUF_PLANE0_PITCH_EXT; attrs[k++] = (EGLint)p0->pitch;
        attrs[k++] = EGL_DMA_BUF_PLANE1_FD_EXT; attrs[k++] = o1->fd;
        attrs[k++] = EGL_DMA_BUF_PLANE1_OFFSET_EXT; attrs[k++] = (EGLint)p1->offset;
        attrs[k++] = EGL_DMA_BUF_PLANE1_PITCH_EXT; attrs[k++] = (EGLint)p1->pitch;
        if (o0->format_modifier != DRM_FORMAT_MOD_INVALID) {
            attrs[k++] = EGL_DMA_BUF_PLANE0_MODIFIER_LO_EXT;
            attrs[k++] = (EGLint)(o0->format_modifier & 0xFFFFFFFFu);
            attrs[k++] = EGL_DMA_BUF_PLANE0_MODIFIER_HI_EXT;
            attrs[k++] = (EGLint)(o0->format_modifier >> 32);
            attrs[k++] = EGL_DMA_BUF_PLANE1_MODIFIER_LO_EXT;
            attrs[k++] = (EGLint)(o1->format_modifier & 0xFFFFFFFFu);
            attrs[k++] = EGL_DMA_BUF_PLANE1_MODIFIER_HI_EXT;
            attrs[k++] = (EGLint)(o1->format_modifier >> 32);
        }
        attrs[k++] = EGL_NONE;

        EGLImageKHR img = dec->fn_eglCreateImageKHR(
            dec->egl_dpy, EGL_NO_CONTEXT, EGL_LINUX_DMA_BUF_EXT, NULL, attrs
        );
        if (img != EGL_NO_IMAGE_KHR) {
            GLuint tex = 0;
            glGenTextures(1, &tex);
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, tex);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            dec->fn_glEGLImageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES, img);

            slot->surface_id = surface_id;
            slot->width = va_frame->width;
            slot->height = va_frame->height;
            slot->is_ext = true;
            slot->imgs[0] = img;
            slot->imgs[1] = EGL_NO_IMAGE_KHR;
            slot->tex[0] = tex;
            slot->tex[1] = 0;
            slot->last_used = dec->dmabuf_lru_tick;
            slot->in_use = true;
            ok = true;
        }
    }

    av_frame_free(&drm_frame);

    if (ok) {
        draw_cached_dmabuf(dec, slot);
        if (surface_id == 0) {
            dmabuf_cache_destroy_entry(dec, slot);
        }
        return true;
    }

    dec->dmabuf_failed_once = true;
    fprintf(stderr, "[GL] EGL DMA-BUF import declined by driver; falling back to NV12 upload\n");
    return false;
}

static bool render_sw_nv12(exd_decoder_t *dec, const AVFrame *frame) {
    AVFrame *sw = NULL;
    const AVFrame *src = frame;

    if (frame->format == AV_PIX_FMT_VAAPI) {
        sw = av_frame_alloc();
        if (!sw) return false;
        sw->format = AV_PIX_FMT_NV12;
        if (av_hwframe_transfer_data(sw, frame, 0) < 0) {
            av_frame_free(&sw);
            return false;
        }
        src = sw;
    }

    int w = src->width;
    int h = src->height;
    bool realloc_tex = (w != dec->sw_tex_w || h != dec->sw_tex_h);

    if (src->format == AV_PIX_FMT_NV12) {
        glUseProgram(dec->prog_nv12);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);

        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, dec->tex_y);
        glPixelStorei(GL_UNPACK_ROW_LENGTH, src->linesize[0]);
        if (realloc_tex) {
            glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, w, h, 0, GL_RED, GL_UNSIGNED_BYTE, src->data[0]);
        } else {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED, GL_UNSIGNED_BYTE, src->data[0]);
        }

        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, dec->tex_uv);
        glPixelStorei(GL_UNPACK_ROW_LENGTH, src->linesize[1] / 2);
        if (realloc_tex) {
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RG8, w / 2, h / 2, 0, GL_RG, GL_UNSIGNED_BYTE, src->data[1]);
        } else {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w / 2, h / 2, GL_RG, GL_UNSIGNED_BYTE, src->data[1]);
        }
        glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
        dec->sw_tex_w = w;
        dec->sw_tex_h = h;

        glBindVertexArray(dec->vao);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    } else if (src->format == AV_PIX_FMT_YUV420P) {
        int cw = w / 2, ch = h / 2;
        uint8_t *uv = (uint8_t *)malloc((size_t)cw * (size_t)ch * 2u);
        if (uv) {
            for (int y = 0; y < ch; y++) {
                const uint8_t *pu = src->data[1] + y * src->linesize[1];
                const uint8_t *pv = src->data[2] + y * src->linesize[2];
                uint8_t *dst = uv + (size_t)y * (size_t)cw * 2u;
                for (int x = 0; x < cw; x++) {
                    dst[2 * x]     = pu[x];
                    dst[2 * x + 1] = pv[x];
                }
            }
            glUseProgram(dec->prog_nv12);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, dec->tex_y);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, src->linesize[0]);
            if (realloc_tex) {
                glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, w, h, 0, GL_RED, GL_UNSIGNED_BYTE, src->data[0]);
            } else {
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED, GL_UNSIGNED_BYTE, src->data[0]);
            }
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, dec->tex_uv);
            if (realloc_tex) {
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RG8, cw, ch, 0, GL_RG, GL_UNSIGNED_BYTE, uv);
            } else {
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, cw, ch, GL_RG, GL_UNSIGNED_BYTE, uv);
            }
            free(uv);
            dec->sw_tex_w = w;
            dec->sw_tex_h = h;

            glBindVertexArray(dec->vao);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        }
    }

    if (sw) {
        av_frame_free(&sw);
    }
    return true;
}

/* ============================================================================
 * Public Decoder API
 * ============================================================================ */
exd_decoder_t *decoder_create(const exd_config_t *cfg) {
    exd_decoder_t *dec = (exd_decoder_t *)calloc(1, sizeof(*dec));
    if (!dec) {
        return NULL;
    }
    if (cfg) {
        dec->cfg = *cfg;
    }

    /* Prefer Wayland on CachyOS, force EGL on X11 so DMA-BUF zero-copy works everywhere */
    SDL_SetHint(SDL_HINT_VIDEO_X11_FORCE_EGL, "1");
    SDL_SetHint(SDL_HINT_RENDER_SCALE_QUALITY, "1");
    SDL_SetHint(SDL_HINT_VIDEO_MINIMIZE_ON_FOCUS_LOSS, "0");

    if (SDL_Init(SDL_INIT_VIDEO | SDL_INIT_GAMECONTROLLER | SDL_INIT_EVENTS) != 0) {
        fprintf(stderr, "[SDL2] SDL_Init failed: %s\n", SDL_GetError());
        free(dec);
        return NULL;
    }

    SDL_GL_SetAttribute(SDL_GL_CONTEXT_PROFILE_MASK, SDL_GL_CONTEXT_PROFILE_ES);
    SDL_GL_SetAttribute(SDL_GL_CONTEXT_MAJOR_VERSION, 3);
    SDL_GL_SetAttribute(SDL_GL_CONTEXT_MINOR_VERSION, 0);
    SDL_GL_SetAttribute(SDL_GL_DOUBLEBUFFER, 1);

    uint32_t win_flags = SDL_WINDOW_OPENGL | SDL_WINDOW_RESIZABLE | SDL_WINDOW_ALLOW_HIGHDPI;
    if (dec->cfg.fullscreen) {
        win_flags |= SDL_WINDOW_FULLSCREEN_DESKTOP;
        dec->is_fullscreen = true;
    }

    dec->window = SDL_CreateWindow(
        "Exynos USB Video v0.4.0 — Waiting for Samsung Galaxy (Exynos Xclipse)...",
        SDL_WINDOWPOS_CENTERED, SDL_WINDOWPOS_CENTERED,
        1280, 720,
        win_flags
    );
    if (!dec->window) {
        fprintf(stderr, "[SDL2] SDL_CreateWindow failed: %s\n", SDL_GetError());
        SDL_Quit();
        free(dec);
        return NULL;
    }

    dec->gl_ctx = SDL_GL_CreateContext(dec->window);
    if (!dec->gl_ctx) {
        fprintf(stderr, "[SDL2] SDL_GL_CreateContext(GLES 3.0) failed: %s\n", SDL_GetError());
        SDL_DestroyWindow(dec->window);
        SDL_Quit();
        free(dec);
        return NULL;
    }

    /* Disable VSync + request Wayland wp_tearing_control_v1 ASYNC presentation when vsync=OFF */
    SDL_GL_SetSwapInterval(dec->cfg.vsync ? 1 : 0);
    if (!dec->cfg.vsync) {
        init_wayland_tearing(&dec->wl_tearing, dec->window);
    }
    dec->wake_event_type = SDL_RegisterEvents(1);

    if (!init_gl_pipeline(dec)) {
        cleanup_wayland_tearing(&dec->wl_tearing);
        SDL_GL_DeleteContext(dec->gl_ctx);
        SDL_DestroyWindow(dec->window);
        SDL_Quit();
        free(dec);
        return NULL;
    }

    glClearColor(0.04f, 0.04f, 0.06f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    SDL_GL_SwapWindow(dec->window);

    pthread_mutex_init(&dec->q_mtx, NULL);
    pthread_cond_init(&dec->q_cond, NULL);
    pthread_mutex_init(&dec->slot_mtx, NULL);
    pthread_mutex_init(&dec->stats_mtx, NULL);

    /* Initialize free packet pool stack (buffers grown lazily on first frames, then reused forever) */
    dec->free_top = PKT_POOL_CAP;
    for (int i = 0; i < PKT_POOL_CAP; i++) {
        dec->free_stack[i] = i;
    }

    exd_fps_meter_reset(&dec->fps_meter);
    dec->thread_running = true;
    if (pthread_create(&dec->decode_thread, NULL, decode_worker_main, dec) != 0) {
        fprintf(stderr, "[DEC] Failed to start decode worker thread\n");
        decoder_destroy(dec);
        return NULL;
    }

    return dec;
}

void decoder_destroy(exd_decoder_t *dec) {
    if (!dec) {
        return;
    }

    pthread_mutex_lock(&dec->q_mtx);
    dec->thread_running = false;
    pthread_cond_broadcast(&dec->q_cond);
    pthread_mutex_unlock(&dec->q_mtx);

    if (dec->decode_thread) {
        pthread_join(dec->decode_thread, NULL);
    }

    while (dec->q_count > 0) {
        queued_pkt_t *it = &dec->q_ring[dec->q_head];
        if (it->is_reconfig) {
            free(it->reconfig_csd);
        }
        dec->q_head = (dec->q_head + 1) % PKT_QUEUE_CAP;
        dec->q_count--;
    }

    for (int i = 0; i < PKT_POOL_CAP; i++) {
        if (dec->pool[i].buf_ref) {
            av_buffer_unref(&dec->pool[i].buf_ref);
        }
    }

    if (dec->latest_frame) {
        av_frame_free(&dec->latest_frame);
    }
    if (dec->hw_device_ctx) {
        av_buffer_unref(&dec->hw_device_ctx);
    }

    if (dec->gl_ready) {
        dmabuf_cache_clear(dec);
        glDeleteTextures(1, &dec->tex_y);
        glDeleteTextures(1, &dec->tex_uv);
        glDeleteTextures(1, &dec->tex_ext);
        glDeleteVertexArrays(1, &dec->vao);
        if (dec->prog_nv12) glDeleteProgram(dec->prog_nv12);
        if (dec->prog_ext) glDeleteProgram(dec->prog_ext);
    }

    cleanup_wayland_tearing(&dec->wl_tearing);
    if (dec->gl_ctx) SDL_GL_DeleteContext(dec->gl_ctx);
    if (dec->window) SDL_DestroyWindow(dec->window);
    SDL_Quit();

    pthread_mutex_destroy(&dec->q_mtx);
    pthread_cond_destroy(&dec->q_cond);
    pthread_mutex_destroy(&dec->slot_mtx);
    pthread_mutex_destroy(&dec->stats_mtx);
    free(dec);
}

static void enqueue_pkt_locked(exd_decoder_t *dec, const queued_pkt_t *item) {
    if (dec->q_count == PKT_QUEUE_CAP) {
        /* Extreme overload guard: recycle oldest queued packet */
        queued_pkt_t evicted = dec->q_ring[dec->q_head];
        dec->q_head = (dec->q_head + 1) % PKT_QUEUE_CAP;
        dec->q_count--;
        if (evicted.is_reconfig) {
            free(evicted.reconfig_csd);
        } else if (evicted.slot_idx >= 0 && dec->free_top < PKT_POOL_CAP) {
            dec->free_stack[dec->free_top++] = evicted.slot_idx;
        }
    }
    dec->q_ring[dec->q_tail] = *item;
    dec->q_tail = (dec->q_tail + 1) % PKT_QUEUE_CAP;
    dec->q_count++;
    pthread_cond_signal(&dec->q_cond);
}

int decoder_configure(exd_decoder_t *dec,
                      const exd_video_config_t *vcfg,
                      const uint8_t *csd,
                      size_t csd_len) {
    if (!dec || !vcfg) {
        return -1;
    }

    uint8_t *copy = NULL;
    if (csd && csd_len > 0) {
        copy = (uint8_t *)malloc(csd_len);
        if (!copy) return -ENOMEM;
        memcpy(copy, csd, csd_len);
    }

    queued_pkt_t item;
    memset(&item, 0, sizeof(item));
    item.slot_idx = -1;
    item.is_reconfig = true;
    item.vcfg = *vcfg;
    item.reconfig_csd = copy;
    item.len = csd_len;

    pthread_mutex_lock(&dec->q_mtx);
    enqueue_pkt_locked(dec, &item);
    pthread_mutex_unlock(&dec->q_mtx);
    return 0;
}

int decoder_submit_packet(exd_decoder_t *dec,
                          const uint8_t *data,
                          size_t len,
                          uint64_t phone_ts_ns,
                          uint64_t host_rx_ns,
                          uint16_t flags) {
    if (!dec || !data || len == 0) {
        return -1;
    }

    /* Borrow a pre-allocated pooled slot under q_mtx (or evict oldest queued frame if saturated) */
    int slot_idx = -1;
    pthread_mutex_lock(&dec->q_mtx);
    if (dec->free_top > 0) {
        slot_idx = dec->free_stack[--dec->free_top];
    } else if (dec->q_count > 0) {
        queued_pkt_t evicted = dec->q_ring[dec->q_head];
        if (!evicted.is_reconfig && evicted.slot_idx >= 0) {
            dec->q_head = (dec->q_head + 1) % PKT_QUEUE_CAP;
            dec->q_count--;
            slot_idx = evicted.slot_idx;
        }
    }
    pthread_mutex_unlock(&dec->q_mtx);

    if (slot_idx < 0) {
        return -ENOMEM;
    }

    pkt_pool_slot_t *slot = &dec->pool[slot_idx];
    size_t needed = len + AV_INPUT_BUFFER_PADDING_SIZE;
    if (!slot->buf_ref || slot->cap < needed || !av_buffer_is_writable(slot->buf_ref)) {
        size_t new_cap = (needed + 65535u) & ~65535u;
        AVBufferRef *nb = av_buffer_alloc(new_cap);
        if (!nb) {
            release_pool_slot(dec, slot_idx);
            return -ENOMEM;
        }
        av_buffer_unref(&slot->buf_ref);
        slot->buf_ref = nb;
        slot->cap = new_cap;
    }

    memcpy(slot->buf_ref->data, data, len);
    memset(slot->buf_ref->data + len, 0, AV_INPUT_BUFFER_PADDING_SIZE);

    pthread_mutex_lock(&dec->stats_mtx);
    dec->stats.frames_received++;
    pthread_mutex_unlock(&dec->stats_mtx);

    queued_pkt_t item;
    memset(&item, 0, sizeof(item));
    item.slot_idx = slot_idx;
    item.len = len;
    item.phone_ts_ns = phone_ts_ns;
    item.host_rx_ns = host_rx_ns;
    item.flags = flags;

    pthread_mutex_lock(&dec->q_mtx);
    enqueue_pkt_locked(dec, &item);
    pthread_mutex_unlock(&dec->q_mtx);
    return 0;
}

int decoder_present_latest(exd_decoder_t *dec) {
    if (!dec || !dec->gl_ready) {
        return 0;
    }

    AVFrame *frame = NULL;
    uint64_t host_rx_ns = 0;

    pthread_mutex_lock(&dec->slot_mtx);
    if (dec->has_new_frame && dec->latest_frame) {
        frame = dec->latest_frame;
        dec->latest_frame = NULL;
        dec->has_new_frame = false;
        host_rx_ns = dec->latest_host_rx_ns;
    }
    pthread_mutex_unlock(&dec->slot_mtx);

    if (!frame) {
        return 0;
    }

    uint64_t render_start_ns = exd_now_ns();
    int draw_w = 0, draw_h = 0;
    int win_w = 0, win_h = 0;
    SDL_GL_GetDrawableSize(dec->window, &draw_w, &draw_h);
    SDL_GetWindowSize(dec->window, &win_w, &win_h);

    /* Skips full-screen glClear when video fills 100% of drawable (e.g. 16:9 fullscreen) */
    compute_aspect_viewport(dec, draw_w, draw_h, win_w, win_h, frame->width, frame->height);

    bool zero_copy = false;
    if (frame->format == AV_PIX_FMT_VAAPI && render_vaapi_dmabuf(dec, frame)) {
        zero_copy = true;
    } else {
        render_sw_nv12(dec, frame);
    }

    SDL_GL_SwapWindow(dec->window);
    uint64_t present_ns = exd_now_ns();
    double rx_to_present_ms = (double)(present_ns - host_rx_ns) / 1e6;
    double swap_ms = (double)(present_ns - render_start_ns) / 1e6;

    av_frame_free(&frame);

    pthread_mutex_lock(&dec->stats_mtx);
    dec->stats.frames_presented++;
    dec->stats.using_zero_copy = zero_copy;
    dec->stats.avg_rx_to_present_ms = (dec->stats.avg_rx_to_present_ms == 0.0)
        ? rx_to_present_ms
        : (dec->stats.avg_rx_to_present_ms * 0.9 + rx_to_present_ms * 0.1);
    dec->stats.avg_swap_ms = (dec->stats.avg_swap_ms == 0.0)
        ? swap_ms
        : (dec->stats.avg_swap_ms * 0.9 + swap_ms * 0.1);
    dec->stats.fps = exd_fps_meter_tick(&dec->fps_meter, present_ns);
    bool update_title = (present_ns - dec->last_title_update_ns >= EXD_TITLE_INTERVAL_NS);
    if (update_title) {
        dec->last_title_update_ns = present_ns;
    }
    exd_stats_t snap = dec->stats;
    pthread_mutex_unlock(&dec->stats_mtx);

    if (update_title) {
        char title[256];
        const char *tear_tag = dec->wl_tearing.active ? "+ASYNC" : "";
        if (snap.avg_usb_rtt_ms > 0.0) {
            snprintf(title, sizeof(title),
                     "Exynos USB Video | %ux%u | %.1f FPS | %s%s%s | Host %.2f ms (dec %.2f / swap %.2f | USB %.2f ms) | skip %llu",
                     snap.width, snap.height, snap.fps,
                     snap.using_hw_decode ? "VA-API" : "CPU",
                     snap.using_zero_copy ? "+DMA-BUF" : "",
                     tear_tag,
                     snap.avg_rx_to_present_ms, snap.avg_decode_ms, snap.avg_swap_ms,
                     snap.avg_usb_rtt_ms,
                     (unsigned long long)snap.frames_superseded);
        } else {
            snprintf(title, sizeof(title),
                     "Exynos USB Video | %ux%u | %.1f FPS | %s%s%s | Host %.2f ms (dec %.2f / swap %.2f) | skip %llu",
                     snap.width, snap.height, snap.fps,
                     snap.using_hw_decode ? "VA-API" : "CPU",
                     snap.using_zero_copy ? "+DMA-BUF" : "",
                     tear_tag,
                     snap.avg_rx_to_present_ms, snap.avg_decode_ms, snap.avg_swap_ms,
                     (unsigned long long)snap.frames_superseded);
        }
        SDL_SetWindowTitle(dec->window, title);
    }

    return 1;
}

void decoder_wait_event(exd_decoder_t *dec, int timeout_ms) {
    (void)dec;
    SDL_WaitEventTimeout(NULL, timeout_ms);
}

void decoder_toggle_fullscreen(exd_decoder_t *dec) {
    if (!dec || !dec->window) {
        return;
    }
    dec->is_fullscreen = !dec->is_fullscreen;
    SDL_SetWindowFullscreen(dec->window,
                            dec->is_fullscreen ? SDL_WINDOW_FULLSCREEN_DESKTOP : 0);
    SDL_GL_SetSwapInterval(dec->cfg.vsync ? 1 : 0);
}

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

void decoder_note_usb_rtt(exd_decoder_t *dec, double rtt_ms) {
    if (!dec || rtt_ms <= 0.0 || rtt_ms > 5000.0) return;
    pthread_mutex_lock(&dec->stats_mtx);
    dec->stats.avg_usb_rtt_ms = (dec->stats.avg_usb_rtt_ms == 0.0)
        ? rtt_ms
        : (dec->stats.avg_usb_rtt_ms * 0.7 + rtt_ms * 0.3);
    pthread_mutex_unlock(&dec->stats_mtx);
}

void decoder_update_title(exd_decoder_t *dec, const char *status_override) {
    if (!dec || !dec->window || !status_override) return;
    SDL_SetWindowTitle(dec->window, status_override);
}
