#ifndef EXYNOS_DISPLAY_PROTOCOL_H
#define EXYNOS_DISPLAY_PROTOCOL_H

#include <stdint.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ============================================================================
 * USB AOA 2.0 (Android Open Accessory) Constants
 * ============================================================================ */
#define EXD_USB_VID_SAMSUNG          0x04E8u
#define EXD_USB_VID_GOOGLE           0x18D1u
#define EXD_USB_PID_AOA              0x2D00u
#define EXD_USB_PID_AOA_ADB          0x2D01u

/* AOA 2.0 Control Requests (bmRequestType = VENDOR) */
#define AOA_REQ_GET_PROTOCOL         51
#define AOA_REQ_SEND_STRING          52
#define AOA_REQ_START_ACCESSORY      53
#define AOA_REQ_REGISTER_HID         54
#define AOA_REQ_UNREGISTER_HID       55
#define AOA_REQ_SET_HID_REPORT_DESC  56
#define AOA_REQ_SEND_HID_EVENT       57

/* AOA Identification Strings (must match Android accessory_filter.xml) */
#define AOA_STR_MANUFACTURER         "CustomDeX"
#define AOA_STR_MODEL                "ExynosXclipseReceiver"
#define AOA_STR_DESC_MIRROR          "MIRROR_NATIVE"
#define AOA_STR_VERSION              "1.0"
#define AOA_STR_URI                  "https://github.com/nayrdev/exynos-xclipse-usb-display"
#define AOA_STR_SERIAL               "EXD-XCLIPSE-0001"

/* AOA String Indices */
#define AOA_STR_IDX_MANUFACTURER     0
#define AOA_STR_IDX_MODEL            1
#define AOA_STR_IDX_DESCRIPTION      2
#define AOA_STR_IDX_VERSION          3
#define AOA_STR_IDX_URI              4
#define AOA_STR_IDX_SERIAL           5

/* AOA HID Virtual Device IDs */
#define AOA_HID_ID_GAMEPAD_BASE      1

/* ============================================================================
 * Binary Wire Framing Protocol (Little-Endian)
 * ============================================================================ */
#define EXD_MAGIC                    0x58445845u /* "EXDX" in LE */
#define EXD_PROTO_VERSION            1u
#define EXD_MAX_PAYLOAD_SIZE         (4u * 1024u * 1024u) /* 4 MiB ceiling per frame */

typedef enum {
    /* Phone -> Host (USB Bulk IN) */
    EXD_PKT_VIDEO_CONFIG   = 0x01, /* exd_video_config_t + optional HEVC VPS/SPS/PPS */
    EXD_PKT_VIDEO_FRAME    = 0x02, /* Raw HEVC Annex-B access unit (IDR or P-frame) */
    EXD_PKT_AUDIO_FRAME    = 0x03, /* Raw uncompressed interleaved Stereo LPCM samples */
    EXD_PKT_HEARTBEAT_ACK  = 0x04, /* Echo of host heartbeat timestamp */
    EXD_PKT_AUDIO_CONFIG   = 0x05, /* exd_audio_config_t (12 bytes) */

    /* Host -> Phone (USB Bulk OUT) */
    EXD_PKT_HID_MOUSE      = 0x10, /* exd_hid_mouse_t -> Shizuku injectInputEvent */
    EXD_PKT_HID_KEY        = 0x11, /* exd_hid_key_t   -> Shizuku injectInputEvent */
    EXD_PKT_CTRL_IDR_REQ   = 0x20, /* Request immediate IDR sync frame (0-byte payload) */
    EXD_PKT_CTRL_BENCH     = 0x21, /* 1-byte payload: 0=off, 1=on, 2=toggle */
    EXD_PKT_HEARTBEAT      = 0x22, /* 8-byte host monotonic ns timestamp */
    EXD_PKT_CTRL_STOP      = 0x2F, /* Graceful stream stop */
} exd_pkt_type_t;

typedef enum {
    EXD_FLAG_NONE          = 0u,
    EXD_FLAG_KEYFRAME      = (1u << 0),
    EXD_FLAG_CODEC_CONFIG  = (1u << 1),
    EXD_FLAG_DISCONTINUITY = (1u << 2),
} exd_pkt_flags_t;

typedef enum {
    EXD_CODEC_HEVC         = 1u,
} exd_codec_t;

typedef enum {
    EXD_AUDIO_FMT_S16LE    = 1u, /* 16-bit signed LE interleaved (1.54 Mbps @ 48kHz stereo) */
    EXD_AUDIO_FMT_F32LE    = 2u, /* 32-bit IEEE float LE interleaved (3.07 Mbps @ 48kHz stereo) */
} exd_audio_fmt_t;

typedef enum {
    EXD_MOUSE_MOVE         = 0u,
    EXD_MOUSE_DOWN         = 1u,
    EXD_MOUSE_UP           = 2u,
    EXD_MOUSE_SCROLL       = 3u,
    EXD_MOUSE_HOVER        = 4u,
} exd_mouse_action_t;

#define EXD_MOUSE_BTN_LEFT     (1u << 0)
#define EXD_MOUSE_BTN_RIGHT    (1u << 1)
#define EXD_MOUSE_BTN_MIDDLE   (1u << 2)
#define EXD_MOUSE_BTN_BACK     (1u << 3)
#define EXD_MOUSE_BTN_FORWARD  (1u << 4)

#define EXD_MOUSE_FLAG_ABS     (1u << 0) /* x,y normalized to [0..65535] */
#define EXD_MOUSE_FLAG_TOUCH   (1u << 1) /* inject as SOURCE_TOUCHSCREEN instead of SOURCE_MOUSE */

typedef enum {
    EXD_KEY_DOWN           = 0u,
    EXD_KEY_UP             = 1u,
} exd_key_action_t;

/* 24-byte packet header */
typedef struct __attribute__((packed)) {
    uint32_t magic;          /* EXD_MAGIC */
    uint8_t  version;        /* EXD_PROTO_VERSION */
    uint8_t  type;           /* exd_pkt_type_t */
    uint16_t flags;          /* exd_pkt_flags_t */
    uint32_t seq;            /* Monotonic packet sequence number */
    uint32_t payload_len;    /* Byte length following this header */
    uint64_t timestamp_ns;   /* Phone SystemClock.elapsedRealtimeNanos() */
} exd_packet_header_t;

/* 16-byte video configuration header (optionally followed by Annex-B CSD) */
typedef struct __attribute__((packed)) {
    uint32_t width;          /* Native mirrored width (e.g. 1080 or 2340) */
    uint32_t height;         /* Native mirrored height (e.g. 2340 or 1080) */
    uint16_t fps;            /* Native refresh rate (e.g. 120 or 60) */
    uint8_t  rotation;       /* Surface.ROTATION_* (0..3) */
    uint8_t  codec;          /* EXD_CODEC_HEVC */
    uint32_t bitrate_bps;    /* Encoder CBR/VBR target bitrate */
} exd_video_config_t;

/* 12-byte lossless LPCM audio configuration header */
typedef struct __attribute__((packed)) {
    uint32_t sample_rate;    /* e.g. 48000 */
    uint8_t  channels;       /* 2 = Stereo */
    uint8_t  format;         /* exd_audio_fmt_t (1=S16LE, 2=F32LE) */
    uint16_t frame_samples;  /* Samples per channel per packet (e.g. 240 = 5ms) */
    uint32_t bitrate_bps;    /* Uncompressed LPCM bitrate (1536000 or 3072000) */
} exd_audio_config_t;

/* 20-byte mouse/touch packet */
typedef struct __attribute__((packed)) {
    uint8_t  action;         /* exd_mouse_action_t */
    uint8_t  buttons;        /* EXD_MOUSE_BTN_* bitmask */
    uint16_t flags;          /* EXD_MOUSE_FLAG_* bitmask */
    int32_t  x;              /* [0..65535] normalized if ABS, else relative dx */
    int32_t  y;              /* [0..65535] normalized if ABS, else relative dy */
    int32_t  vscroll;        /* Vertical scroll delta * 120 */
    int32_t  hscroll;        /* Horizontal scroll delta * 120 */
} exd_hid_mouse_t;

/* 12-byte keyboard packet */
typedef struct __attribute__((packed)) {
    uint8_t  action;         /* exd_key_action_t */
    uint8_t  repeat;         /* Repeat count */
    uint16_t reserved;
    uint32_t android_keycode;/* Android KeyEvent.KEYCODE_* */
    uint32_t metastate;      /* Android KeyEvent.META_* */
} exd_hid_key_t;

/* 13-byte AOA 2.0 Kernel HID Gamepad Report (sent via AOA_REQ_SEND_HID_EVENT) */
typedef struct __attribute__((packed)) {
    uint16_t buttons;        /* 16 buttons: A,B,X,Y,LB,RB,Back,Start,Guide,LS,RS,... */
    uint8_t  hat;            /* 0..7 = N,NE,E,SE,S,SW,W,NW; 8 = centered */
    int16_t  lx;             /* -32768..32767 */
    int16_t  ly;             /* -32768..32767 */
    int16_t  rx;             /* -32768..32767 */
    int16_t  ry;             /* -32768..32767 */
    uint8_t  lt;             /* 0..255 */
    uint8_t  rt;             /* 0..255 */
} exd_aoa_gamepad_report_t;

_Static_assert(sizeof(exd_packet_header_t) == 24, "exd_packet_header_t must be 24 bytes");
_Static_assert(sizeof(exd_video_config_t) == 16, "exd_video_config_t must be 16 bytes");
_Static_assert(sizeof(exd_audio_config_t) == 12, "exd_audio_config_t must be 12 bytes");
_Static_assert(sizeof(exd_hid_mouse_t) == 20, "exd_hid_mouse_t must be 20 bytes");
_Static_assert(sizeof(exd_hid_key_t) == 12, "exd_hid_key_t must be 12 bytes");
_Static_assert(sizeof(exd_aoa_gamepad_report_t) == 13, "exd_aoa_gamepad_report_t must be 13 bytes");

#ifdef __cplusplus
}
#endif

#endif /* EXYNOS_DISPLAY_PROTOCOL_H */
