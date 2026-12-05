#define COBJMACROS
#define CINTERFACE

#include "win_receiver.h"

#include <d3d11.h>
#include <d3d9.h>
#include <dxgi.h>
#include <dxgi1_2.h>
#include <dxgi1_5.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <libavcodec/avcodec.h>
#include <libavutil/avutil.h>
#include <libavutil/frame.h>
#include <libavutil/hwcontext.h>
#include <libavutil/hwcontext_d3d11va.h>
#include <libavutil/hwcontext_dxva2.h>

#ifndef DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING
#define DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING 0x00000800
#endif
#ifndef DXGI_PRESENT_ALLOW_TEARING
#define DXGI_PRESENT_ALLOW_TEARING 0x00000200u
#endif
#ifndef D3DFMT_NV12
#define D3DFMT_NV12 ((D3DFORMAT)MAKEFOURCC('N','V','1','2'))
#endif

#define WIN_PKT_QUEUE_CAP 32

typedef HRESULT (WINAPI *PFN_D3D11CreateDevice)(
    IDXGIAdapter*, D3D_DRIVER_TYPE, HMODULE, UINT,
    const D3D_FEATURE_LEVEL*, UINT, UINT,
    ID3D11Device**, D3D_FEATURE_LEVEL*, ID3D11DeviceContext**
);
typedef HRESULT (WINAPI *PFN_Direct3DCreate9Ex)(UINT, IDirect3D9Ex**);
typedef IDirect3D9* (WINAPI *PFN_Direct3DCreate9)(UINT);

typedef struct {
    uint8_t *data;
    size_t   len;
    uint64_t phone_ts_ns;
    uint64_t host_rx_ns;
    uint16_t flags;
    bool     is_reconfig;
    exd_video_config_t vcfg;
} win_pkt_t;

typedef enum {
    RENDER_NONE  = 0,
    RENDER_D3D11 = 1,
    RENDER_D3D9  = 2,
    RENDER_GDI   = 3,
} render_backend_t;

struct exd_win_decoder {
    HWND             hwnd;
    exd_win_config_t cfg;
    render_backend_t backend;

    /* Dynamic DLL handles (zero hard-link crash on clean Win7) */
    HMODULE mod_d3d11;
    HMODULE mod_d3d9;

    /* Direct3D 11 + VideoProcessor (Zero-copy D3D11VA on Win8/10/11 & Win7 Platform Update) */
    ID3D11Device                *d3d11_dev;
    ID3D11DeviceContext         *d3d11_ctx;
    IDXGISwapChain              *swap_chain;
    ID3D11VideoDevice           *vid_dev;
    ID3D11VideoContext          *vid_ctx;
    ID3D11VideoProcessorEnumerator *vp_enum;
    ID3D11VideoProcessor        *vp;
    ID3D11VideoProcessorOutputView *vp_out_view;
    ID3D11Texture2D             *sw_tex;
    bool                         d3d11_sw_use_bgra;
    UINT                         sw_tex_w;
    UINT                         sw_tex_h;
    uint8_t                     *sw_stage_buf;
    size_t                       sw_stage_cap;
    UINT                         vp_in_w;
    UINT                         vp_in_h;
    UINT                         vp_out_w;
    UINT                         vp_out_h;
    bool                         allow_tearing;
    bool                         flip_model;

    /* Direct3D 9Ex / D3D9 fallback (100% built into clean Windows 7 SP1 + Radeon HD 5450 + Wine) */
    IDirect3D9Ex       *d3d9_ex;
    IDirect3D9         *d3d9;
    IDirect3DDevice9Ex *d3d9_dev_ex;
    IDirect3DDevice9   *d3d9_dev;
    IDirect3DSurface9  *d3d9_surf;
    UINT                d3d9_surf_w;
    UINT                d3d9_surf_h;
    D3DFORMAT           d3d9_surf_fmt;
    bool                d3d9_nv12_ok;

    /* GDI StretchDIBits ultimate failsafe buffer */
    uint8_t            *gdi_bgra_buf;
    size_t              gdi_bgra_cap;

    /* Window client dimensions */
    int win_w;
    int win_h;
    bool resize_pending;
    volatile LONG has_presented_frame;

    /* FFmpeg HEVC decoder (decode thread) */
    const AVCodec  *codec;
    AVCodecContext *codec_ctx;
    AVBufferRef    *hw_device_ctx;
    enum AVPixelFormat hw_pix_fmt;
    bool            hw_decode_active;
    bool            hw_hevc_unsupported;
    int             sw_thread_count;
    uint8_t        *csd_buf;
    size_t          csd_len;
    bool            csd_pending;

    /* Packet queue (USB thread -> Decode thread) */
    CRITICAL_SECTION   q_cs;
    CONDITION_VARIABLE q_cv;
    win_pkt_t          q_ring[WIN_PKT_QUEUE_CAP];
    int                q_head;
    int                q_tail;
    int                q_count;
    bool               thread_running;
    HANDLE             decode_thread;

    /* Strict depth-1 latest decoded frame slot */
    CRITICAL_SECTION   slot_cs;
    AVFrame           *latest_frame;
    uint64_t           latest_host_rx_ns;
    bool               has_new_frame;

    /* Telemetry & viewport */
    CRITICAL_SECTION   stats_cs;
    exd_viewport_t     viewport;
    exd_stats_t        stats;
    char               audio_label[32];
    uint64_t           fps_window_start_ns;
    uint64_t           fps_window_frames;
    uint64_t           last_title_update_ns;
};

/* ============================================================================
 * Aspect Ratio Viewport Helper
 * ============================================================================ */
static void compute_aspect_rect(exd_win_decoder_t *dec,
                                int dst_w, int dst_h,
                                int src_w, int src_h,
                                RECT *out_rect) {
    if (dst_w <= 0) dst_w = 1;
    if (dst_h <= 0) dst_h = 1;
    if (src_w <= 0) src_w = dst_w;
    if (src_h <= 0) src_h = dst_h;

    double dst_ar = (double)dst_w / (double)dst_h;
    double src_ar = (double)src_w / (double)src_h;
    int vx = 0, vy = 0, vw = dst_w, vh = dst_h;

    if (src_ar > dst_ar) {
        vw = dst_w;
        vh = (int)llround((double)dst_w / src_ar);
        vy = (dst_h - vh) / 2;
    } else {
        vh = dst_h;
        vw = (int)llround((double)dst_h * src_ar);
        vx = (dst_w - vw) / 2;
    }

    out_rect->left   = vx;
    out_rect->top    = vy;
    out_rect->right  = vx + vw;
    out_rect->bottom = vy + vh;

    EnterCriticalSection(&dec->stats_cs);
    dec->viewport.video_x  = vx;
    dec->viewport.video_y  = vy;
    dec->viewport.video_w  = vw;
    dec->viewport.video_h  = vh;
    dec->viewport.source_w = src_w;
    dec->viewport.source_h = src_h;
    LeaveCriticalSection(&dec->stats_cs);
}

/* ============================================================================
 * Fast BT.709 NV12/YUV420P -> X8R8G8B8 fallback (only for adapters lacking NV12 StretchRect)
 * ============================================================================ */
static inline uint8_t clamp_u8(int v) {
    return (uint8_t)(v < 0 ? 0 : (v > 255 ? 255 : v));
}

static void convert_yuv_to_bgra(const AVFrame *f, uint8_t *dst, int dst_pitch) {
    int w = f->width;
    int h = f->height;
    bool is_nv12 = (f->format == AV_PIX_FMT_NV12);
    for (int y = 0; y < h; y++) {
        const uint8_t *py = f->data[0] + y * f->linesize[0];
        const uint8_t *puv = f->data[1] + (y >> 1) * f->linesize[1];
        const uint8_t *pv  = is_nv12 ? NULL : (f->data[2] + (y >> 1) * f->linesize[2]);
        uint8_t *row = dst + y * dst_pitch;
        for (int x = 0; x < w; x++) {
            int Y = ((int)py[x] - 16) * 298;
            int U = is_nv12 ? ((int)puv[(x & ~1)] - 128) : ((int)puv[x >> 1] - 128);
            int V = is_nv12 ? ((int)puv[(x & ~1) + 1] - 128) : ((int)pv[x >> 1] - 128);
            int R = (Y + 459 * V + 128) >> 8;
            int G = (Y - 55 * U - 136 * V + 128) >> 8;
            int B = (Y + 541 * U + 128) >> 8;
            row[x * 4 + 0] = clamp_u8(B);
            row[x * 4 + 1] = clamp_u8(G);
            row[x * 4 + 2] = clamp_u8(R);
            row[x * 4 + 3] = 255;
        }
    }
}

/* ============================================================================
 * Direct3D 11 + VideoProcessor Backend (Zero-Copy D3D11VA)
 * ============================================================================ */
static void d3d11_release_vp(exd_win_decoder_t *dec) {
    if (dec->vp_out_view) { ID3D11VideoProcessorOutputView_Release(dec->vp_out_view); dec->vp_out_view = NULL; }
    if (dec->vp)          { ID3D11VideoProcessor_Release(dec->vp); dec->vp = NULL; }
    if (dec->vp_enum)     { ID3D11VideoProcessorEnumerator_Release(dec->vp_enum); dec->vp_enum = NULL; }
    if (dec->sw_tex)      { ID3D11Texture2D_Release(dec->sw_tex); dec->sw_tex = NULL; }
    dec->sw_tex_w = dec->sw_tex_h = 0;
    dec->vp_in_w = dec->vp_in_h = dec->vp_out_w = dec->vp_out_h = 0;
}

static bool d3d11_ensure_vp(exd_win_decoder_t *dec, UINT in_w, UINT in_h, UINT out_w, UINT out_h) {
    if (dec->vp && dec->vp_out_view &&
        dec->vp_in_w == in_w && dec->vp_in_h == in_h &&
        dec->vp_out_w == out_w && dec->vp_out_h == out_h) {
        return true;
    }

    d3d11_release_vp(dec);

    D3D11_VIDEO_PROCESSOR_CONTENT_DESC desc;
    memset(&desc, 0, sizeof(desc));
    desc.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
    desc.InputWidth = in_w;
    desc.InputHeight = in_h;
    desc.OutputWidth = out_w;
    desc.OutputHeight = out_h;
    desc.Usage = D3D11_VIDEO_USAGE_PLAYBACK_NORMAL;

    HRESULT hr = ID3D11VideoDevice_CreateVideoProcessorEnumerator(dec->vid_dev, &desc, &dec->vp_enum);
    if (FAILED(hr)) return false;

    hr = ID3D11VideoDevice_CreateVideoProcessor(dec->vid_dev, dec->vp_enum, 0, &dec->vp);
    if (FAILED(hr)) { d3d11_release_vp(dec); return false; }

    ID3D11Texture2D *backbuf = NULL;
    hr = IDXGISwapChain_GetBuffer(dec->swap_chain, 0, &IID_ID3D11Texture2D, (void **)&backbuf);
    if (FAILED(hr) || !backbuf) { d3d11_release_vp(dec); return false; }

    D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC ov_desc;
    memset(&ov_desc, 0, sizeof(ov_desc));
    ov_desc.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
    ov_desc.Texture2D.MipSlice = 0;
    hr = ID3D11VideoDevice_CreateVideoProcessorOutputView(
        dec->vid_dev, (ID3D11Resource *)backbuf, dec->vp_enum, &ov_desc, &dec->vp_out_view
    );
    ID3D11Texture2D_Release(backbuf);
    if (FAILED(hr)) { d3d11_release_vp(dec); return false; }

    /* Configure BT.709 limited-range YCbCr -> full-range RGB + black letterbox background */
    D3D11_VIDEO_PROCESSOR_COLOR_SPACE in_cs;
    memset(&in_cs, 0, sizeof(in_cs));
    in_cs.YCbCr_Matrix = 1; /* BT.709 */
    in_cs.Nominal_Range = D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_16_235;
    ID3D11VideoContext_VideoProcessorSetStreamColorSpace(dec->vid_ctx, dec->vp, 0, &in_cs);

    D3D11_VIDEO_PROCESSOR_COLOR_SPACE out_cs;
    memset(&out_cs, 0, sizeof(out_cs));
    out_cs.Nominal_Range = D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_0_255;
    ID3D11VideoContext_VideoProcessorSetOutputColorSpace(dec->vid_ctx, dec->vp, &out_cs);

    D3D11_VIDEO_COLOR bg;
    memset(&bg, 0, sizeof(bg));
    bg.RGBA.A = 1.0f;
    ID3D11VideoContext_VideoProcessorSetOutputBackgroundColor(dec->vid_ctx, dec->vp, FALSE, &bg);

    dec->vp_in_w = in_w;
    dec->vp_in_h = in_h;
    dec->vp_out_w = out_w;
    dec->vp_out_h = out_h;
    return true;
}

static bool init_d3d11_backend(exd_win_decoder_t *dec) {
    dec->mod_d3d11 = LoadLibraryW(L"d3d11.dll");
    if (!dec->mod_d3d11) return false;

    PFN_D3D11CreateDevice fn_create =
        (PFN_D3D11CreateDevice)(void *)GetProcAddress(dec->mod_d3d11, "D3D11CreateDevice");
    if (!fn_create) return false;

    D3D_FEATURE_LEVEL levels[] = {
        D3D_FEATURE_LEVEL_11_1,
        D3D_FEATURE_LEVEL_11_0,
        D3D_FEATURE_LEVEL_10_1,
        D3D_FEATURE_LEVEL_10_0
    };
    D3D_FEATURE_LEVEL obtained = D3D_FEATURE_LEVEL_11_0;
    UINT flags = D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT;

    HRESULT hr = fn_create(NULL, D3D_DRIVER_TYPE_HARDWARE, NULL, flags,
                           levels, 4, D3D11_SDK_VERSION,
                           &dec->d3d11_dev, &obtained, &dec->d3d11_ctx);
    if (FAILED(hr)) {
        /* Retry on Win7 without 11_1 feature level */
        hr = fn_create(NULL, D3D_DRIVER_TYPE_HARDWARE, NULL, flags,
                       &levels[1], 3, D3D11_SDK_VERSION,
                       &dec->d3d11_dev, &obtained, &dec->d3d11_ctx);
    }
    if (FAILED(hr) || !dec->d3d11_dev) return false;

    /* Enable multithread protection so FFmpeg D3D11VA decode thread shares the device safely */
    ID3D10Multithread *mt = NULL;
    if (SUCCEEDED(ID3D11Device_QueryInterface(dec->d3d11_dev, &IID_ID3D10Multithread, (void **)&mt)) && mt) {
        ID3D10Multithread_SetMultithreadProtected(mt, TRUE);
        ID3D10Multithread_Release(mt);
    }

    /* Verify ID3D11VideoDevice & ID3D11VideoContext (required for shader-free VideoProcessorBlt) */
    if (FAILED(ID3D11Device_QueryInterface(dec->d3d11_dev, &IID_ID3D11VideoDevice, (void **)&dec->vid_dev)) ||
        FAILED(ID3D11DeviceContext_QueryInterface(dec->d3d11_ctx, &IID_ID3D11VideoContext, (void **)&dec->vid_ctx))) {
        return false;
    }

    /* Obtain DXGI factory from device */
    IDXGIDevice *dxgi_dev = NULL;
    IDXGIAdapter *adapter = NULL;
    IDXGIFactory *factory = NULL;
    hr = ID3D11Device_QueryInterface(dec->d3d11_dev, &IID_IDXGIDevice, (void **)&dxgi_dev);
    if (SUCCEEDED(hr) && dxgi_dev) {
        hr = IDXGIDevice_GetAdapter(dxgi_dev, &adapter);
        if (SUCCEEDED(hr) && adapter) {
            hr = IDXGIAdapter_GetParent(adapter, &IID_IDXGIFactory, (void **)&factory);
            IDXGIAdapter_Release(adapter);
        }
        IDXGIDevice_Release(dxgi_dev);
    }
    if (FAILED(hr) || !factory) return false;

    /* Probe DXGI tearing support (Windows 10/11 low-latency flip model) */
    static const GUID kIID_IDXGIFactory5 = {
        0x7632e1f5, 0xee65, 0x4dca, { 0x87, 0xfd, 0x84, 0xcd, 0x75, 0xf8, 0x83, 0x8d }
    };
    IDXGIFactory5 *factory5 = NULL;
    if (SUCCEEDED(IDXGIFactory_QueryInterface(factory, &kIID_IDXGIFactory5, (void **)&factory5)) && factory5) {
        BOOL tearing = FALSE;
        if (SUCCEEDED(IDXGIFactory5_CheckFeatureSupport(factory5, DXGI_FEATURE_PRESENT_ALLOW_TEARING,
                                                        &tearing, sizeof(tearing))) && tearing) {
            dec->allow_tearing = true;
        }
        IDXGIFactory5_Release(factory5);
    }

    DXGI_SWAP_CHAIN_DESC sc;
    memset(&sc, 0, sizeof(sc));
    sc.BufferDesc.Width = (UINT)(dec->win_w > 0 ? dec->win_w : 1280);
    sc.BufferDesc.Height = (UINT)(dec->win_h > 0 ? dec->win_h : 720);
    sc.BufferDesc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    sc.SampleDesc.Count = 1;
    sc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    sc.OutputWindow = dec->hwnd;
    sc.Windowed = TRUE;

    /* Try FLIP_DISCARD + ALLOW_TEARING first (Win10/11 lowest latency), fallback to DISCARD (Win7/8) */
    sc.BufferCount = 2;
    sc.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
    sc.Flags = dec->allow_tearing ? DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING : 0;
    hr = IDXGIFactory_CreateSwapChain(factory, (IUnknown *)dec->d3d11_dev, &sc, &dec->swap_chain);
    if (SUCCEEDED(hr)) {
        dec->flip_model = true;
    } else {
        dec->allow_tearing = false;
        dec->flip_model = false;
        sc.BufferCount = 1;
        sc.SwapEffect = DXGI_SWAP_EFFECT_DISCARD;
        sc.Flags = 0;
        hr = IDXGIFactory_CreateSwapChain(factory, (IUnknown *)dec->d3d11_dev, &sc, &dec->swap_chain);
    }

    IDXGIFactory_MakeWindowAssociation(factory, dec->hwnd, DXGI_MWA_NO_ALT_ENTER);
    IDXGIFactory_Release(factory);

    if (FAILED(hr) || !dec->swap_chain) return false;

    /* Verify VideoProcessor works on a quick probe (e.g. catches software/Wine stubs cleanly) */
    if (!d3d11_ensure_vp(dec, 1280, 720, sc.BufferDesc.Width, sc.BufferDesc.Height)) {
        return false;
    }

    dec->backend = RENDER_D3D11;
    return true;
}

static void cleanup_d3d11_backend(exd_win_decoder_t *dec) {
    d3d11_release_vp(dec);
    if (dec->swap_chain) { IDXGISwapChain_Release(dec->swap_chain); dec->swap_chain = NULL; }
    if (dec->vid_ctx)    { ID3D11VideoContext_Release(dec->vid_ctx); dec->vid_ctx = NULL; }
    if (dec->vid_dev)    { ID3D11VideoDevice_Release(dec->vid_dev); dec->vid_dev = NULL; }
    if (dec->d3d11_ctx)  { ID3D11DeviceContext_Release(dec->d3d11_ctx); dec->d3d11_ctx = NULL; }
    if (dec->d3d11_dev)  { ID3D11Device_Release(dec->d3d11_dev); dec->d3d11_dev = NULL; }
    if (dec->mod_d3d11)  { FreeLibrary(dec->mod_d3d11); dec->mod_d3d11 = NULL; }
}

static bool d3d11_ensure_sw_tex(exd_win_decoder_t *dec, UINT in_w, UINT in_h) {
    UINT tw = (in_w + 1u) & ~1u;
    UINT th = (in_h + 1u) & ~1u;
    if (dec->sw_tex && dec->sw_tex_w == tw && dec->sw_tex_h == th) {
        return true;
    }
    if (dec->sw_tex) {
        ID3D11Texture2D_Release(dec->sw_tex);
        dec->sw_tex = NULL;
    }

    /* Try D3D11_USAGE_DEFAULT + NV12 first (spec-legal on DX11 GPUs; uploaded via UpdateSubresource) */
    if (!dec->d3d11_sw_use_bgra) {
        D3D11_TEXTURE2D_DESC td;
        memset(&td, 0, sizeof(td));
        td.Width = tw;
        td.Height = th;
        td.MipLevels = 1;
        td.ArraySize = 1;
        td.Format = DXGI_FORMAT_NV12;
        td.SampleDesc.Count = 1;
        td.Usage = D3D11_USAGE_DEFAULT;
        td.BindFlags = 0;

        if (SUCCEEDED(ID3D11Device_CreateTexture2D(dec->d3d11_dev, &td, NULL, &dec->sw_tex)) && dec->sw_tex) {
            /* Probe VideoProcessorInputView immediately so legacy GPUs (e.g. HD 5450) fall back cleanly */
            D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC iv;
            memset(&iv, 0, sizeof(iv));
            iv.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
            ID3D11VideoProcessorInputView *test_iv = NULL;
            if (SUCCEEDED(ID3D11VideoDevice_CreateVideoProcessorInputView(
                    dec->vid_dev, (ID3D11Resource *)dec->sw_tex, dec->vp_enum, &iv, &test_iv)) && test_iv) {
                ID3D11VideoProcessorInputView_Release(test_iv);
                dec->sw_tex_w = tw;
                dec->sw_tex_h = th;
                return true;
            }
            ID3D11Texture2D_Release(dec->sw_tex);
            dec->sw_tex = NULL;
        }
        /* Adapter does not support NV12 VideoProcessor input — switch to universal BGRA texture */
        dec->d3d11_sw_use_bgra = true;
    }

    D3D11_TEXTURE2D_DESC td;
    memset(&td, 0, sizeof(td));
    td.Width = tw;
    td.Height = th;
    td.MipLevels = 1;
    td.ArraySize = 1;
    td.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    td.SampleDesc.Count = 1;
    td.Usage = D3D11_USAGE_DEFAULT;
    td.BindFlags = D3D11_BIND_SHADER_RESOURCE;

    if (FAILED(ID3D11Device_CreateTexture2D(dec->d3d11_dev, &td, NULL, &dec->sw_tex)) || !dec->sw_tex) {
        return false;
    }
    dec->sw_tex_w = tw;
    dec->sw_tex_h = th;
    return true;
}

static bool d3d11_render_frame(exd_win_decoder_t *dec, const AVFrame *frame) {
    if (dec->resize_pending && dec->win_w > 0 && dec->win_h > 0) {
        d3d11_release_vp(dec);
        UINT flags = dec->allow_tearing ? DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING : 0;
        IDXGISwapChain_ResizeBuffers(dec->swap_chain, 0,
                                     (UINT)dec->win_w, (UINT)dec->win_h,
                                     DXGI_FORMAT_UNKNOWN, flags);
        dec->resize_pending = false;
    }

    UINT out_w = (UINT)(dec->win_w > 0 ? dec->win_w : 1280);
    UINT out_h = (UINT)(dec->win_h > 0 ? dec->win_h : 720);
    UINT in_w  = (UINT)frame->width;
    UINT in_h  = (UINT)frame->height;

    if (!d3d11_ensure_vp(dec, in_w, in_h, out_w, out_h)) return false;

    ID3D11Texture2D *src_tex = NULL;
    UINT array_slice = 0;

    if (frame->format == AV_PIX_FMT_D3D11) {
        /* TRUE ZERO-COPY: texture lives directly in VRAM from D3D11VA hardware decode! */
        src_tex = (ID3D11Texture2D *)frame->data[0];
        array_slice = (UINT)(intptr_t)frame->data[1];
    } else {
        /* CPU fallback frame -> upload via spec-legal UpdateSubresource (NV12 or BGRA on legacy DX11 GPUs) */
        AVFrame *sw = NULL;
        const AVFrame *f = frame;
        if (frame->format == AV_PIX_FMT_DXVA2_VLD) {
            sw = av_frame_alloc();
            if (!sw) return false;
            sw->format = AV_PIX_FMT_NV12;
            if (av_hwframe_transfer_data(sw, frame, 0) < 0) {
                av_frame_free(&sw);
                return false;
            }
            f = sw;
        }

        if (!d3d11_ensure_sw_tex(dec, in_w, in_h)) {
            if (sw) av_frame_free(&sw);
            return false;
        }

        UINT tw = dec->sw_tex_w;
        UINT th = dec->sw_tex_h;

        if (!dec->d3d11_sw_use_bgra) {
            size_t need = (size_t)tw * (size_t)th * 3u / 2u;
            if (dec->sw_stage_cap < need) {
                uint8_t *nb = (uint8_t *)realloc(dec->sw_stage_buf, need);
                if (!nb) { if (sw) av_frame_free(&sw); return false; }
                dec->sw_stage_buf = nb;
                dec->sw_stage_cap = need;
            }
            uint8_t *dst_y = dec->sw_stage_buf;
            for (UINT y = 0; y < in_h; y++) {
                memcpy(dst_y + (size_t)y * tw, f->data[0] + y * f->linesize[0], in_w);
            }
            uint8_t *dst_uv = dst_y + (size_t)tw * th;
            UINT ch = in_h / 2, cw = in_w / 2;
            if (f->format == AV_PIX_FMT_NV12) {
                for (UINT y = 0; y < ch; y++) {
                    memcpy(dst_uv + (size_t)y * tw, f->data[1] + y * f->linesize[1], in_w);
                }
            } else {
                for (UINT y = 0; y < ch; y++) {
                    const uint8_t *pu = f->data[1] + y * f->linesize[1];
                    const uint8_t *pv = f->data[2] + y * f->linesize[2];
                    uint8_t *row = dst_uv + (size_t)y * tw;
                    for (UINT x = 0; x < cw; x++) {
                        row[2 * x]     = pu[x];
                        row[2 * x + 1] = pv[x];
                    }
                }
            }
            ID3D11DeviceContext_UpdateSubresource(dec->d3d11_ctx, (ID3D11Resource *)dec->sw_tex,
                                                  0, NULL, dec->sw_stage_buf, tw, 0);
        } else {
            size_t need = (size_t)tw * (size_t)th * 4u;
            if (dec->sw_stage_cap < need) {
                uint8_t *nb = (uint8_t *)realloc(dec->sw_stage_buf, need);
                if (!nb) { if (sw) av_frame_free(&sw); return false; }
                dec->sw_stage_buf = nb;
                dec->sw_stage_cap = need;
            }
            convert_yuv_to_bgra(f, dec->sw_stage_buf, (int)(tw * 4u));
            ID3D11DeviceContext_UpdateSubresource(dec->d3d11_ctx, (ID3D11Resource *)dec->sw_tex,
                                                  0, NULL, dec->sw_stage_buf, tw * 4u, 0);
        }

        if (sw) av_frame_free(&sw);
        src_tex = dec->sw_tex;
        array_slice = 0;
    }

    D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC iv_desc;
    memset(&iv_desc, 0, sizeof(iv_desc));
    iv_desc.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
    iv_desc.Texture2D.ArraySlice = array_slice;

    ID3D11VideoProcessorInputView *in_view = NULL;
    HRESULT hr = ID3D11VideoDevice_CreateVideoProcessorInputView(
        dec->vid_dev, (ID3D11Resource *)src_tex, dec->vp_enum, &iv_desc, &in_view
    );
    if (FAILED(hr) || !in_view) return false;

    RECT src_rc = { 0, 0, (LONG)in_w, (LONG)in_h };
    RECT dst_rc;
    compute_aspect_rect(dec, (int)out_w, (int)out_h, (int)in_w, (int)in_h, &dst_rc);

    ID3D11VideoContext_VideoProcessorSetStreamSourceRect(dec->vid_ctx, dec->vp, 0, TRUE, &src_rc);
    ID3D11VideoContext_VideoProcessorSetStreamDestRect(dec->vid_ctx, dec->vp, 0, TRUE, &dst_rc);
    RECT target_rc = { 0, 0, (LONG)out_w, (LONG)out_h };
    ID3D11VideoContext_VideoProcessorSetOutputTargetRect(dec->vid_ctx, dec->vp, TRUE, &target_rc);

    D3D11_VIDEO_PROCESSOR_STREAM stream;
    memset(&stream, 0, sizeof(stream));
    stream.Enable = TRUE;
    stream.pInputSurface = in_view;

    hr = ID3D11VideoContext_VideoProcessorBlt(dec->vid_ctx, dec->vp, dec->vp_out_view, 0, 1, &stream);
    ID3D11VideoProcessorInputView_Release(in_view);
    if (FAILED(hr)) return false;

    UINT sync_interval = dec->cfg.vsync ? 1u : 0u;
    UINT present_flags = (!dec->cfg.vsync && dec->allow_tearing) ? DXGI_PRESENT_ALLOW_TEARING : 0u;
    IDXGISwapChain_Present(dec->swap_chain, sync_interval, present_flags);
    return true;
}

/* ============================================================================
 * Direct3D 9Ex / D3D9 Universal Fallback Backend (Clean Windows 7 SP1 + Wine)
 * ============================================================================ */
static bool init_d3d9_backend(exd_win_decoder_t *dec) {
    dec->mod_d3d9 = LoadLibraryW(L"d3d9.dll");
    if (!dec->mod_d3d9) return false;

    D3DPRESENT_PARAMETERS pp;
    memset(&pp, 0, sizeof(pp));
    pp.Windowed = TRUE;
    pp.SwapEffect = D3DSWAPEFFECT_DISCARD;
    pp.hDeviceWindow = dec->hwnd;
    pp.BackBufferFormat = D3DFMT_X8R8G8B8;
    pp.BackBufferWidth = (UINT)(dec->win_w > 0 ? dec->win_w : 1280);
    pp.BackBufferHeight = (UINT)(dec->win_h > 0 ? dec->win_h : 720);
    pp.PresentationInterval = dec->cfg.vsync ? D3DPRESENT_INTERVAL_ONE : D3DPRESENT_INTERVAL_IMMEDIATE;

    PFN_Direct3DCreate9Ex fn_ex =
        (PFN_Direct3DCreate9Ex)(void *)GetProcAddress(dec->mod_d3d9, "Direct3DCreate9Ex");
    if (fn_ex && SUCCEEDED(fn_ex(D3D_SDK_VERSION, &dec->d3d9_ex)) && dec->d3d9_ex) {
        HRESULT hr = IDirect3D9Ex_CreateDeviceEx(
            dec->d3d9_ex, D3DADAPTER_DEFAULT, D3DDEVTYPE_HAL, dec->hwnd,
            D3DCREATE_HARDWARE_VERTEXPROCESSING | D3DCREATE_MULTITHREADED | D3DCREATE_FPU_PRESERVE,
            &pp, NULL, &dec->d3d9_dev_ex
        );
        if (SUCCEEDED(hr) && dec->d3d9_dev_ex) {
            dec->d3d9_dev = (IDirect3DDevice9 *)dec->d3d9_dev_ex;
            dec->d3d9_nv12_ok = SUCCEEDED(IDirect3D9Ex_CheckDeviceFormatConversion(
                dec->d3d9_ex, D3DADAPTER_DEFAULT, D3DDEVTYPE_HAL, D3DFMT_NV12, D3DFMT_X8R8G8B8
            ));
            dec->backend = RENDER_D3D9;
            return true;
        }
    }

    PFN_Direct3DCreate9 fn9 =
        (PFN_Direct3DCreate9)(void *)GetProcAddress(dec->mod_d3d9, "Direct3DCreate9");
    if (fn9) {
        dec->d3d9 = fn9(D3D_SDK_VERSION);
        if (dec->d3d9) {
            HRESULT hr = IDirect3D9_CreateDevice(
                dec->d3d9, D3DADAPTER_DEFAULT, D3DDEVTYPE_HAL, dec->hwnd,
                D3DCREATE_HARDWARE_VERTEXPROCESSING | D3DCREATE_MULTITHREADED | D3DCREATE_FPU_PRESERVE,
                &pp, &dec->d3d9_dev
            );
            if (FAILED(hr)) {
                hr = IDirect3D9_CreateDevice(
                    dec->d3d9, D3DADAPTER_DEFAULT, D3DDEVTYPE_HAL, dec->hwnd,
                    D3DCREATE_SOFTWARE_VERTEXPROCESSING | D3DCREATE_MULTITHREADED,
                    &pp, &dec->d3d9_dev
                );
            }
            if (SUCCEEDED(hr) && dec->d3d9_dev) {
                dec->d3d9_nv12_ok = SUCCEEDED(IDirect3D9_CheckDeviceFormatConversion(
                    dec->d3d9, D3DADAPTER_DEFAULT, D3DDEVTYPE_HAL, D3DFMT_NV12, D3DFMT_X8R8G8B8
                ));
                dec->backend = RENDER_D3D9;
                return true;
            }
        }
    }
    return false;
}

static void cleanup_d3d9_backend(exd_win_decoder_t *dec) {
    if (dec->d3d9_surf)   { IDirect3DSurface9_Release(dec->d3d9_surf); dec->d3d9_surf = NULL; }
    if (dec->d3d9_dev_ex) { IDirect3DDevice9Ex_Release(dec->d3d9_dev_ex); dec->d3d9_dev_ex = NULL; dec->d3d9_dev = NULL; }
    else if (dec->d3d9_dev) { IDirect3DDevice9_Release(dec->d3d9_dev); dec->d3d9_dev = NULL; }
    if (dec->d3d9_ex)     { IDirect3D9Ex_Release(dec->d3d9_ex); dec->d3d9_ex = NULL; }
    if (dec->d3d9)        { IDirect3D9_Release(dec->d3d9); dec->d3d9 = NULL; }
    if (dec->mod_d3d9)    { FreeLibrary(dec->mod_d3d9); dec->mod_d3d9 = NULL; }
}

static bool d3d9_render_frame(exd_win_decoder_t *dec, const AVFrame *frame) {
    if (!dec->d3d9_dev) return false;

    if (dec->resize_pending && dec->win_w > 0 && dec->win_h > 0) {
        if (dec->d3d9_surf) { IDirect3DSurface9_Release(dec->d3d9_surf); dec->d3d9_surf = NULL; }
        D3DPRESENT_PARAMETERS pp;
        memset(&pp, 0, sizeof(pp));
        pp.Windowed = TRUE;
        pp.SwapEffect = D3DSWAPEFFECT_DISCARD;
        pp.hDeviceWindow = dec->hwnd;
        pp.BackBufferFormat = D3DFMT_X8R8G8B8;
        pp.BackBufferWidth = (UINT)dec->win_w;
        pp.BackBufferHeight = (UINT)dec->win_h;
        pp.PresentationInterval = dec->cfg.vsync ? D3DPRESENT_INTERVAL_ONE : D3DPRESENT_INTERVAL_IMMEDIATE;
        if (dec->d3d9_dev_ex) {
            IDirect3DDevice9Ex_ResetEx(dec->d3d9_dev_ex, &pp, NULL);
        } else {
            IDirect3DDevice9_Reset(dec->d3d9_dev, &pp);
        }
        dec->resize_pending = false;
    }

    AVFrame *sw = NULL;
    const AVFrame *f = frame;
    if (frame->format == AV_PIX_FMT_DXVA2_VLD || frame->format == AV_PIX_FMT_D3D11) {
        sw = av_frame_alloc();
        if (!sw) return false;
        sw->format = AV_PIX_FMT_NV12;
        if (av_hwframe_transfer_data(sw, frame, 0) < 0) {
            av_frame_free(&sw);
            return false;
        }
        f = sw;
    }

    UINT w = (UINT)f->width;
    UINT h = (UINT)f->height;
    D3DFORMAT want_fmt = dec->d3d9_nv12_ok ? D3DFMT_NV12 : D3DFMT_X8R8G8B8;

    if (!dec->d3d9_surf || dec->d3d9_surf_w != w || dec->d3d9_surf_h != h || dec->d3d9_surf_fmt != want_fmt) {
        if (dec->d3d9_surf) { IDirect3DSurface9_Release(dec->d3d9_surf); dec->d3d9_surf = NULL; }
        HRESULT hr = IDirect3DDevice9_CreateOffscreenPlainSurface(
            dec->d3d9_dev, w, h, want_fmt, D3DPOOL_DEFAULT, &dec->d3d9_surf, NULL
        );
        if (FAILED(hr) && want_fmt == D3DFMT_NV12) {
            dec->d3d9_nv12_ok = false;
            want_fmt = D3DFMT_X8R8G8B8;
            hr = IDirect3DDevice9_CreateOffscreenPlainSurface(
                dec->d3d9_dev, w, h, want_fmt, D3DPOOL_DEFAULT, &dec->d3d9_surf, NULL
            );
        }
        if (FAILED(hr) || !dec->d3d9_surf) {
            if (sw) av_frame_free(&sw);
            return false;
        }
        dec->d3d9_surf_w = w;
        dec->d3d9_surf_h = h;
        dec->d3d9_surf_fmt = want_fmt;
    }

    D3DLOCKED_RECT lr;
    if (SUCCEEDED(IDirect3DSurface9_LockRect(dec->d3d9_surf, &lr, NULL, D3DLOCK_DISCARD))) {
        if (want_fmt == D3DFMT_NV12) {
            uint8_t *dst_y = (uint8_t *)lr.pBits;
            for (UINT y = 0; y < h; y++) {
                memcpy(dst_y + y * lr.Pitch, f->data[0] + y * f->linesize[0], w);
            }
            uint8_t *dst_uv = dst_y + h * lr.Pitch;
            UINT ch = h / 2, cw = w / 2;
            if (f->format == AV_PIX_FMT_NV12) {
                for (UINT y = 0; y < ch; y++) {
                    memcpy(dst_uv + y * lr.Pitch, f->data[1] + y * f->linesize[1], w);
                }
            } else {
                for (UINT y = 0; y < ch; y++) {
                    const uint8_t *pu = f->data[1] + y * f->linesize[1];
                    const uint8_t *pv = f->data[2] + y * f->linesize[2];
                    uint8_t *row = dst_uv + y * lr.Pitch;
                    for (UINT x = 0; x < cw; x++) {
                        row[2 * x] = pu[x];
                        row[2 * x + 1] = pv[x];
                    }
                }
            }
        } else {
            convert_yuv_to_bgra(f, (uint8_t *)lr.pBits, lr.Pitch);
        }
        IDirect3DSurface9_UnlockRect(dec->d3d9_surf);
    }
    if (sw) av_frame_free(&sw);

    IDirect3DSurface9 *backbuf = NULL;
    if (FAILED(IDirect3DDevice9_GetBackBuffer(dec->d3d9_dev, 0, 0, D3DBACKBUFFER_TYPE_MONO, &backbuf))) {
        return false;
    }

    IDirect3DDevice9_Clear(dec->d3d9_dev, 0, NULL, D3DCLEAR_TARGET, D3DCOLOR_XRGB(0, 0, 0), 1.0f, 0);
    RECT dst_rc;
    compute_aspect_rect(dec, dec->win_w, dec->win_h, (int)w, (int)h, &dst_rc);
    IDirect3DDevice9_StretchRect(dec->d3d9_dev, dec->d3d9_surf, NULL, backbuf, &dst_rc, D3DTEXF_LINEAR);
    IDirect3DSurface9_Release(backbuf);

    if (dec->d3d9_dev_ex) {
        IDirect3DDevice9Ex_PresentEx(dec->d3d9_dev_ex, NULL, NULL, NULL, NULL,
                                     dec->cfg.vsync ? 0 : D3DPRESENT_DONOTWAIT);
    } else {
        IDirect3DDevice9_Present(dec->d3d9_dev, NULL, NULL, NULL, NULL);
    }
    return true;
}

/* ============================================================================
 * Win32 GDI StretchDIBits Ultimate Failsafe (Works on literally any Windows GPU)
 * ============================================================================ */
static bool gdi_render_frame(exd_win_decoder_t *dec, const AVFrame *frame) {
    AVFrame *sw = NULL;
    const AVFrame *f = frame;
    if (frame->format == AV_PIX_FMT_DXVA2_VLD || frame->format == AV_PIX_FMT_D3D11) {
        sw = av_frame_alloc();
        if (!sw) return false;
        sw->format = AV_PIX_FMT_NV12;
        if (av_hwframe_transfer_data(sw, frame, 0) < 0) {
            av_frame_free(&sw);
            return false;
        }
        f = sw;
    }

    int w = f->width;
    int h = f->height;
    size_t need = (size_t)w * (size_t)h * 4u;
    if (dec->gdi_bgra_cap < need) {
        uint8_t *nb = (uint8_t *)realloc(dec->gdi_bgra_buf, need);
        if (!nb) { if (sw) av_frame_free(&sw); return false; }
        dec->gdi_bgra_buf = nb;
        dec->gdi_bgra_cap = need;
    }
    convert_yuv_to_bgra(f, dec->gdi_bgra_buf, w * 4);
    if (sw) av_frame_free(&sw);

    HDC hdc = GetDC(dec->hwnd);
    if (!hdc) return false;

    RECT dst_rc;
    compute_aspect_rect(dec, dec->win_w, dec->win_h, w, h, &dst_rc);

    /* Fill letterbox bars if aspect ratio differs */
    HBRUSH blk = (HBRUSH)GetStockObject(BLACK_BRUSH);
    if (dst_rc.left > 0) {
        RECT r = { 0, 0, dst_rc.left, dec->win_h };
        FillRect(hdc, &r, blk);
        RECT r2 = { dst_rc.right, 0, dec->win_w, dec->win_h };
        FillRect(hdc, &r2, blk);
    }
    if (dst_rc.top > 0) {
        RECT r = { 0, 0, dec->win_w, dst_rc.top };
        FillRect(hdc, &r, blk);
        RECT r2 = { 0, dst_rc.bottom, dec->win_w, dec->win_h };
        FillRect(hdc, &r2, blk);
    }

    BITMAPINFO bmi;
    memset(&bmi, 0, sizeof(bmi));
    bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    bmi.bmiHeader.biWidth = w;
    bmi.bmiHeader.biHeight = -h; /* Top-down DIB */
    bmi.bmiHeader.biPlanes = 1;
    bmi.bmiHeader.biBitCount = 32;
    bmi.bmiHeader.biCompression = BI_RGB;

    SetStretchBltMode(hdc, HALFTONE);
    StretchDIBits(hdc,
                  dst_rc.left, dst_rc.top,
                  dst_rc.right - dst_rc.left, dst_rc.bottom - dst_rc.top,
                  0, 0, w, h,
                  dec->gdi_bgra_buf, &bmi, DIB_RGB_COLORS, SRCCOPY);
    ReleaseDC(dec->hwnd, hdc);
    return true;
}

static void update_backend_name(exd_win_decoder_t *dec) {
    const char *gfx = (dec->backend == RENDER_D3D11) ? "D3D11"
                    : (dec->backend == RENDER_D3D9)  ? "D3D9Ex"
                    : "GDI";
    EnterCriticalSection(&dec->stats_cs);
    if (dec->hw_decode_active && !dec->hw_hevc_unsupported) {
        snprintf(dec->stats.backend_name, sizeof(dec->stats.backend_name), "%s+%s",
                 (dec->hw_pix_fmt == AV_PIX_FMT_D3D11) ? "D3D11VA" : "DXVA2", gfx);
    } else {
        snprintf(dec->stats.backend_name, sizeof(dec->stats.backend_name), "CPU-%dT+%s",
                 dec->sw_thread_count > 0 ? dec->sw_thread_count : 1, gfx);
    }
    LeaveCriticalSection(&dec->stats_cs);
}

/* ============================================================================
 * FFmpeg HEVC Hardware Decoder (D3D11VA -> DXVA2 -> Multi-Thread SSE4/AVX CPU)
 * ============================================================================ */
static enum AVPixelFormat get_hw_format(AVCodecContext *ctx, const enum AVPixelFormat *fmts) {
    exd_win_decoder_t *dec = (exd_win_decoder_t *)ctx->opaque;
    for (const enum AVPixelFormat *p = fmts; *p != AV_PIX_FMT_NONE; p++) {
        if (*p == dec->hw_pix_fmt) return *p;
    }
    /* GPU (e.g. Radeon HD 5450 UVD 2.2) lacks HEVC HW decode -> flag multi-thread CPU reopen! */
    dec->hw_hevc_unsupported = true;
    for (const enum AVPixelFormat *p = fmts; *p != AV_PIX_FMT_NONE; p++) {
        if (*p == AV_PIX_FMT_YUV420P || *p == AV_PIX_FMT_NV12) return *p;
    }
    return fmts[0];
}

static void close_ffmpeg(exd_win_decoder_t *dec) {
    if (dec->codec_ctx) avcodec_free_context(&dec->codec_ctx);
}

static bool init_hw_device(exd_win_decoder_t *dec) {
    if (dec->cfg.force_sw_decode || dec->hw_hevc_unsupported) return false;
    if (dec->hw_device_ctx) return true;

    /* Path 1: Share our exact ID3D11Device for ZERO-COPY D3D11VA (Win8/10/11 & Win7 Platform Update) */
    if (dec->backend == RENDER_D3D11 && dec->d3d11_dev) {
        AVBufferRef *hw = av_hwdevice_ctx_alloc(AV_HWDEVICE_TYPE_D3D11VA);
        if (hw) {
            AVHWDeviceContext *hwctx = (AVHWDeviceContext *)hw->data;
            AVD3D11VADeviceContext *d3d11_hw = (AVD3D11VADeviceContext *)hwctx->hwctx;
            ID3D11Device_AddRef(dec->d3d11_dev);
            d3d11_hw->device = dec->d3d11_dev;
            if (av_hwdevice_ctx_init(hw) == 0) {
                dec->hw_device_ctx = hw;
                dec->hw_pix_fmt = AV_PIX_FMT_D3D11;
                return true;
            }
            av_buffer_unref(&hw);
        }
    }

    /* Path 2: DXVA2 hardware decode (Windows 7 SP1 universal hardware HEVC decode) */
    AVBufferRef *dxva = NULL;
    if (av_hwdevice_ctx_create(&dxva, AV_HWDEVICE_TYPE_DXVA2, NULL, NULL, 0) == 0) {
        dec->hw_device_ctx = dxva;
        dec->hw_pix_fmt = AV_PIX_FMT_DXVA2_VLD;
        return true;
    }

    return false;
}

static int open_ffmpeg(exd_win_decoder_t *dec) {
    close_ffmpeg(dec);
    if (!dec->codec) {
        dec->codec = avcodec_find_decoder(AV_CODEC_ID_HEVC);
        if (!dec->codec) return -1;
    }

    dec->codec_ctx = avcodec_alloc_context3(dec->codec);
    if (!dec->codec_ctx) return -1;

    dec->codec_ctx->opaque = dec;
    dec->codec_ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
    dec->codec_ctx->flags2 |= AV_CODEC_FLAG2_FAST;

    dec->hw_decode_active = init_hw_device(dec);
    if (dec->hw_decode_active) {
        dec->codec_ctx->hw_device_ctx = av_buffer_ref(dec->hw_device_ctx);
        dec->codec_ctx->get_format = get_hw_format;
        dec->codec_ctx->thread_count = 1;
        dec->sw_thread_count = 1;
    } else {
        /* Multi-threaded SSE4/AVX CPU decode (capped at 4 threads: fast on i5-2400 with minimal pipeline) */
        SYSTEM_INFO si;
        GetSystemInfo(&si);
        int threads = (int)si.dwNumberOfProcessors;
        if (threads > 4) threads = 4;
        if (threads < 2) threads = 2;
        dec->sw_thread_count = threads;
        dec->codec_ctx->thread_count = threads;
        dec->codec_ctx->thread_type = FF_THREAD_FRAME | FF_THREAD_SLICE;
    }

    AVDictionary *opts = NULL;
    av_dict_set(&opts, "flags", "low_delay", 0);
    int rc = avcodec_open2(dec->codec_ctx, dec->codec, &opts);
    av_dict_free(&opts);
    if (rc < 0) {
        close_ffmpeg(dec);
        return rc;
    }

    update_backend_name(dec);
    return 0;
}

static void publish_latest_frame(exd_win_decoder_t *dec, AVFrame *frame, uint64_t host_rx_ns) {
    EnterCriticalSection(&dec->slot_cs);
    if (dec->has_new_frame && dec->latest_frame) {
        av_frame_free(&dec->latest_frame);
        EnterCriticalSection(&dec->stats_cs);
        dec->stats.frames_superseded++;
        LeaveCriticalSection(&dec->stats_cs);
    }
    dec->latest_frame = frame;
    dec->latest_host_rx_ns = host_rx_ns;
    dec->has_new_frame = true;
    LeaveCriticalSection(&dec->slot_cs);

    /* Instant 0ms wakeup to Win32 main thread */
    PostMessageW(dec->hwnd, WM_EXD_FRAME_READY, 0, 0);
}

static DWORD WINAPI decode_thread_fn(LPVOID arg) {
    exd_win_decoder_t *dec = (exd_win_decoder_t *)arg;
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_HIGHEST);

    AVPacket *pkt = av_packet_alloc();
    if (!pkt) return 0;
    open_ffmpeg(dec);

    while (true) {
        EnterCriticalSection(&dec->q_cs);
        while (dec->q_count == 0 && dec->thread_running) {
            SleepConditionVariableCS(&dec->q_cv, &dec->q_cs, INFINITE);
        }
        if (!dec->thread_running && dec->q_count == 0) {
            LeaveCriticalSection(&dec->q_cs);
            break;
        }
        win_pkt_t item = dec->q_ring[dec->q_head];
        dec->q_head = (dec->q_head + 1) % WIN_PKT_QUEUE_CAP;
        dec->q_count--;
        LeaveCriticalSection(&dec->q_cs);

        if (item.is_reconfig) {
            free(dec->csd_buf);
            dec->csd_buf = item.data;
            dec->csd_len = item.len;
            dec->csd_pending = (dec->csd_buf && dec->csd_len > 0);
            open_ffmpeg(dec);
            EnterCriticalSection(&dec->stats_cs);
            dec->stats.width = item.vcfg.width;
            dec->stats.height = item.vcfg.height;
            dec->stats.source_fps = item.vcfg.fps;
            LeaveCriticalSection(&dec->stats_cs);
            continue;
        }

        if (!dec->codec_ctx && open_ffmpeg(dec) != 0) {
            free(item.data);
            continue;
        }

        uint8_t *merged = NULL;
        const uint8_t *send_ptr = item.data;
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
        av_packet_unref(pkt);
        if (av_new_packet(pkt, (int)send_len) == 0) {
            memcpy(pkt->data, send_ptr, send_len);
            pkt->pts = (int64_t)item.phone_ts_ns;
            if (avcodec_send_packet(dec->codec_ctx, pkt) == 0) {
                while (true) {
                    AVFrame *f = av_frame_alloc();
                    if (!f) break;
                    if (avcodec_receive_frame(dec->codec_ctx, f) == 0) {
                        double dec_ms = (double)(exd_now_ns() - t0) / 1e6;
                        EnterCriticalSection(&dec->stats_cs);
                        dec->stats.frames_decoded++;
                        dec->stats.avg_decode_ms = (dec->stats.avg_decode_ms == 0.0)
                            ? dec_ms : (dec->stats.avg_decode_ms * 0.9 + dec_ms * 0.1);
                        if (f->width > 0 && f->height > 0) {
                            dec->stats.width = (uint32_t)f->width;
                            dec->stats.height = (uint32_t)f->height;
                        }
                        LeaveCriticalSection(&dec->stats_cs);
                        publish_latest_frame(dec, f, item.host_rx_ns);
                    } else {
                        av_frame_free(&f);
                        break;
                    }
                }
            }
        }

        /* If legacy GPU (e.g. HD 5450) rejected HEVC HW decode, switch immediately to multi-core CPU SIMD! */
        if (dec->hw_hevc_unsupported && dec->hw_decode_active) {
            if (dec->cfg.verbose) {
                fprintf(stderr, "[WIN-DEC] GPU lacks HEVC HW decode — switching to multi-core CPU SIMD\n");
            }
            dec->csd_pending = (dec->csd_buf && dec->csd_len > 0);
            open_ffmpeg(dec);
        }

        free(merged);
        free(item.data);
    }

    av_packet_free(&pkt);
    close_ffmpeg(dec);
    free(dec->csd_buf);
    dec->csd_buf = NULL;
    return 0;
}

/* ============================================================================
 * Public Windows Decoder API
 * ============================================================================ */
exd_win_decoder_t *win_decoder_create(HWND hwnd, const exd_win_config_t *cfg) {
    exd_win_decoder_t *dec = (exd_win_decoder_t *)calloc(1, sizeof(*dec));
    if (!dec) return NULL;
    dec->hwnd = hwnd;
    if (cfg) dec->cfg = *cfg;

    RECT rc;
    GetClientRect(hwnd, &rc);
    dec->win_w = rc.right - rc.left;
    dec->win_h = rc.bottom - rc.top;
    if (dec->win_w <= 0) dec->win_w = 1280;
    if (dec->win_h <= 0) dec->win_h = 720;

    InitializeCriticalSection(&dec->q_cs);
    InitializeConditionVariable(&dec->q_cv);
    InitializeCriticalSection(&dec->slot_cs);
    InitializeCriticalSection(&dec->stats_cs);

    bool ok = false;
    if (!dec->cfg.force_d3d9) {
        ok = init_d3d11_backend(dec);
        if (!ok) cleanup_d3d11_backend(dec);
    }
    if (!ok) {
        ok = init_d3d9_backend(dec);
        if (!ok) cleanup_d3d9_backend(dec);
    }
    if (!ok) {
        /* Guaranteed fallback so even legacy/headless/RDP drivers still display video */
        dec->backend = RENDER_GDI;
        ok = true;
    }

    snprintf(dec->audio_label, sizeof(dec->audio_label), "Standby");
    dec->fps_window_start_ns = exd_now_ns();
    dec->thread_running = true;
    dec->decode_thread = CreateThread(NULL, 0, decode_thread_fn, dec, 0, NULL);
    return dec;
}

void win_decoder_destroy(exd_win_decoder_t *dec) {
    if (!dec) return;
    EnterCriticalSection(&dec->q_cs);
    dec->thread_running = false;
    WakeAllConditionVariable(&dec->q_cv);
    LeaveCriticalSection(&dec->q_cs);

    if (dec->decode_thread) {
        WaitForSingleObject(dec->decode_thread, 3000);
        CloseHandle(dec->decode_thread);
    }
    while (dec->q_count > 0) {
        free(dec->q_ring[dec->q_head].data);
        dec->q_head = (dec->q_head + 1) % WIN_PKT_QUEUE_CAP;
        dec->q_count--;
    }
    if (dec->latest_frame) av_frame_free(&dec->latest_frame);
    if (dec->hw_device_ctx) av_buffer_unref(&dec->hw_device_ctx);

    cleanup_d3d11_backend(dec);
    cleanup_d3d9_backend(dec);
    free(dec->sw_stage_buf);
    free(dec->gdi_bgra_buf);

    DeleteCriticalSection(&dec->q_cs);
    DeleteCriticalSection(&dec->slot_cs);
    DeleteCriticalSection(&dec->stats_cs);
    free(dec);
}

void win_decoder_on_resize(exd_win_decoder_t *dec, int width, int height) {
    if (!dec || width <= 0 || height <= 0) return;
    dec->win_w = width;
    dec->win_h = height;
    dec->resize_pending = true;
}

int win_decoder_configure(exd_win_decoder_t *dec,
                          const exd_video_config_t *vcfg,
                          const uint8_t *csd,
                          size_t csd_len) {
    if (!dec || !vcfg) return -1;
    uint8_t *copy = NULL;
    if (csd && csd_len > 0) {
        copy = (uint8_t *)malloc(csd_len);
        if (!copy) return -1;
        memcpy(copy, csd, csd_len);
    }
    EnterCriticalSection(&dec->q_cs);
    if (dec->q_count == WIN_PKT_QUEUE_CAP) {
        free(dec->q_ring[dec->q_head].data);
        dec->q_head = (dec->q_head + 1) % WIN_PKT_QUEUE_CAP;
        dec->q_count--;
    }
    win_pkt_t *slot = &dec->q_ring[dec->q_tail];
    memset(slot, 0, sizeof(*slot));
    slot->is_reconfig = true;
    slot->vcfg = *vcfg;
    slot->data = copy;
    slot->len = csd_len;
    dec->q_tail = (dec->q_tail + 1) % WIN_PKT_QUEUE_CAP;
    dec->q_count++;
    WakeConditionVariable(&dec->q_cv);
    LeaveCriticalSection(&dec->q_cs);
    return 0;
}

int win_decoder_submit_packet(exd_win_decoder_t *dec,
                              const uint8_t *data,
                              size_t len,
                              uint64_t phone_ts_ns,
                              uint64_t host_rx_ns,
                              uint16_t flags) {
    if (!dec || !data || len == 0) return -1;
    uint8_t *copy = (uint8_t *)malloc(len);
    if (!copy) return -1;
    memcpy(copy, data, len);

    EnterCriticalSection(&dec->stats_cs);
    dec->stats.frames_received++;
    LeaveCriticalSection(&dec->stats_cs);

    EnterCriticalSection(&dec->q_cs);
    if (dec->q_count == WIN_PKT_QUEUE_CAP) {
        free(dec->q_ring[dec->q_head].data);
        dec->q_head = (dec->q_head + 1) % WIN_PKT_QUEUE_CAP;
        dec->q_count--;
    }
    win_pkt_t *slot = &dec->q_ring[dec->q_tail];
    memset(slot, 0, sizeof(*slot));
    slot->data = copy;
    slot->len = len;
    slot->phone_ts_ns = phone_ts_ns;
    slot->host_rx_ns = host_rx_ns;
    slot->flags = flags;
    dec->q_tail = (dec->q_tail + 1) % WIN_PKT_QUEUE_CAP;
    dec->q_count++;
    WakeConditionVariable(&dec->q_cv);
    LeaveCriticalSection(&dec->q_cs);
    return 0;
}

int win_decoder_present_latest(exd_win_decoder_t *dec) {
    if (!dec) return 0;
    AVFrame *frame = NULL;
    uint64_t host_rx_ns = 0;

    EnterCriticalSection(&dec->slot_cs);
    if (dec->has_new_frame && dec->latest_frame) {
        frame = dec->latest_frame;
        dec->latest_frame = NULL;
        dec->has_new_frame = false;
        host_rx_ns = dec->latest_host_rx_ns;
    }
    LeaveCriticalSection(&dec->slot_cs);

    if (!frame) return 0;

    bool ok = false;
    if (dec->backend == RENDER_D3D11) {
        ok = d3d11_render_frame(dec, frame);
        if (!ok) {
            /* Automatic live hot-fallback on legacy DX11 drivers (e.g. Radeon HD 5450): D3D11 -> D3D9Ex -> GDI */
            if (dec->cfg.verbose) {
                fprintf(stderr, "[WIN-GFX] D3D11 present failed — hot-falling back to D3D9Ex/GDI\n");
            }
            cleanup_d3d11_backend(dec);
            if (init_d3d9_backend(dec)) {
                dec->backend = RENDER_D3D9;
                update_backend_name(dec);
                ok = d3d9_render_frame(dec, frame);
            }
            if (!ok) {
                cleanup_d3d9_backend(dec);
                dec->backend = RENDER_GDI;
                update_backend_name(dec);
                ok = gdi_render_frame(dec, frame);
            }
        }
    } else if (dec->backend == RENDER_D3D9) {
        ok = d3d9_render_frame(dec, frame);
        if (!ok) {
            cleanup_d3d9_backend(dec);
            dec->backend = RENDER_GDI;
            update_backend_name(dec);
            ok = gdi_render_frame(dec, frame);
        }
    } else if (dec->backend == RENDER_GDI) {
        ok = gdi_render_frame(dec, frame);
    }

    uint64_t present_ns = exd_now_ns();
    double rx_to_present = (double)(present_ns - host_rx_ns) / 1e6;
    av_frame_free(&frame);

    if (!ok) return 0;

    InterlockedExchange(&dec->has_presented_frame, 1);

    EnterCriticalSection(&dec->stats_cs);
    dec->stats.frames_presented++;
    dec->stats.avg_rx_to_present_ms = (dec->stats.avg_rx_to_present_ms == 0.0)
        ? rx_to_present : (dec->stats.avg_rx_to_present_ms * 0.9 + rx_to_present * 0.1);
    dec->fps_window_frames++;
    uint64_t dt = present_ns - dec->fps_window_start_ns;
    if (dt >= 1000000000ULL) {
        dec->stats.fps = (double)dec->fps_window_frames * 1e9 / (double)dt;
        dec->fps_window_frames = 0;
        dec->fps_window_start_ns = present_ns;
    }
    bool update_title = (present_ns - dec->last_title_update_ns >= 500000000ULL);
    if (update_title) dec->last_title_update_ns = present_ns;
    exd_stats_t snap = dec->stats;
    char aud_snap[32];
    strncpy(aud_snap, dec->audio_label, sizeof(aud_snap) - 1);
    aud_snap[sizeof(aud_snap) - 1] = '\0';
    LeaveCriticalSection(&dec->stats_cs);

    if (update_title) {
        wchar_t title[256];
        swprintf(title, 256,
                 L"Exynos USB Video | %ux%u | %.1f FPS | %hs | Audio %hs | Host %.2f ms",
                 snap.width, snap.height, snap.fps, snap.backend_name,
                 aud_snap, snap.avg_rx_to_present_ms);
        SetWindowTextW(dec->hwnd, title);
    }
    return 1;
}

void win_decoder_reset_session(exd_win_decoder_t *dec) {
    if (!dec) return;
    InterlockedExchange(&dec->has_presented_frame, 0);
    EnterCriticalSection(&dec->slot_cs);
    if (dec->latest_frame) {
        av_frame_free(&dec->latest_frame);
        dec->latest_frame = NULL;
    }
    dec->has_new_frame = false;
    LeaveCriticalSection(&dec->slot_cs);
    EnterCriticalSection(&dec->stats_cs);
    snprintf(dec->audio_label, sizeof(dec->audio_label), "Standby");
    LeaveCriticalSection(&dec->stats_cs);
    InvalidateRect(dec->hwnd, NULL, FALSE);
}

bool win_decoder_has_frame(exd_win_decoder_t *dec) {
    if (!dec) return false;
    return InterlockedCompareExchange(&dec->has_presented_frame, 0, 0) != 0;
}

void win_decoder_set_audio_label(exd_win_decoder_t *dec, const char *label) {
    if (!dec || !label) return;
    EnterCriticalSection(&dec->stats_cs);
    strncpy(dec->audio_label, label, sizeof(dec->audio_label) - 1);
    dec->audio_label[sizeof(dec->audio_label) - 1] = '\0';
    LeaveCriticalSection(&dec->stats_cs);
}

void win_decoder_get_viewport(exd_win_decoder_t *dec, exd_viewport_t *vp) {
    if (!dec || !vp) return;
    EnterCriticalSection(&dec->stats_cs);
    *vp = dec->viewport;
    LeaveCriticalSection(&dec->stats_cs);
}

void win_decoder_get_stats(exd_win_decoder_t *dec, exd_stats_t *stats) {
    if (!dec || !stats) return;
    EnterCriticalSection(&dec->stats_cs);
    *stats = dec->stats;
    LeaveCriticalSection(&dec->stats_cs);
}
