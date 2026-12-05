#define _POSIX_C_SOURCE 200809L

#include "receiver.h"

#include <getopt.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static atomic_bool g_quit = false;

uint64_t exd_now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static void on_signal(int sig) {
    (void)sig;
    atomic_store(&g_quit, true);
}

static void sleep_us(unsigned int us) {
    struct timespec ts;
    ts.tv_sec = us / 1000000u;
    ts.tv_nsec = (long)(us % 1000000u) * 1000L;
    nanosleep(&ts, NULL);
}

typedef struct {
    exd_decoder_t    *dec;
    exd_audio_t      *aud;
    exd_usb_stream_t *stream;
    atomic_bool       disconnected;
    bool              verbose;
} app_ctx_t;

static void on_usb_packet(const exd_packet_header_t *hdr,
                          const uint8_t *payload,
                          uint64_t host_rx_ns,
                          void *userdata) {
    app_ctx_t *app = (app_ctx_t *)userdata;
    if (!app || !app->dec) return;

    switch (hdr->type) {
        case EXD_PKT_VIDEO_CONFIG: {
            if (hdr->payload_len < sizeof(exd_video_config_t) || !payload) {
                return;
            }
            exd_video_config_t vcfg;
            memcpy(&vcfg, payload, sizeof(vcfg));
            const uint8_t *csd = (hdr->payload_len > sizeof(vcfg))
                ? (payload + sizeof(vcfg))
                : NULL;
            size_t csd_len = hdr->payload_len - sizeof(vcfg);
            decoder_configure(app->dec, &vcfg, csd, csd_len);
            break;
        }

        case EXD_PKT_VIDEO_FRAME: {
            if (hdr->payload_len == 0 || !payload) {
                return;
            }
            decoder_submit_packet(app->dec, payload, hdr->payload_len,
                                  hdr->timestamp_ns, host_rx_ns, hdr->flags);
            break;
        }

        case EXD_PKT_AUDIO_CONFIG: {
            if (hdr->payload_len < sizeof(exd_audio_config_t) || !payload || !app->aud) {
                return;
            }
            exd_audio_config_t acfg;
            memcpy(&acfg, payload, sizeof(acfg));
            audio_configure(app->aud, &acfg);
            break;
        }

        case EXD_PKT_AUDIO_FRAME: {
            if (hdr->payload_len == 0 || !payload || !app->aud) {
                return;
            }
            audio_push_pcm(app->aud, payload, hdr->payload_len);
            break;
        }

        case EXD_PKT_HEARTBEAT_ACK: {
            if (hdr->payload_len >= sizeof(uint64_t) && payload) {
                uint64_t sent_ns = 0;
                memcpy(&sent_ns, payload, sizeof(sent_ns));
                if (host_rx_ns > sent_ns) {
                    double rtt_ms = (double)(host_rx_ns - sent_ns) / 1e6;
                    decoder_note_usb_rtt(app->dec, rtt_ms);
                    if (app->verbose) {
                        fprintf(stderr, "[USB] RTT heartbeat: %.2f ms\n", rtt_ms);
                    }
                }
            }
            break;
        }

        default:
            break;
    }
}

static void on_usb_disconnect(void *userdata) {
    app_ctx_t *app = (app_ctx_t *)userdata;
    if (app) {
        atomic_store(&app->disconnected, true);
    }
}

static void print_usage(const char *prog) {
    fprintf(stderr,
            "exynos-xclipse-receiver — Ultra-Low-Latency USB 2.0 AOA Display Mirror\n"
            "Usage: %s [options]\n\n"
            "Options:\n"
            "  -f, --fullscreen        Start in borderless fullscreen mode\n"
            "  -n, --no-wait           Exit if no Samsung/AOA phone is connected (default: auto-wait)\n"
            "  -s, --vsync             Enable VSync (adds up to 1 frame latency; default: OFF)\n"
            "  -t, --touch-mouse       Inject pointer clicks as TOUCHSCREEN instead of MOUSE\n"
            "  -b, --benchmark         Enable glass-to-glass latency benchmark overlay on connect\n"
            "  -d, --vaapi-dev <path>  DRM render node for VA-API (default: /dev/dri/renderD128)\n"
            "      --sw-decode         Force CPU HEVC decode instead of VA-API\n"
            "      --desc <string>     Custom AOA description payload (default: MIRROR_NATIVE)\n"
            "  -v, --verbose           Verbose transport & latency diagnostics\n"
            "  -h, --help              Show this help\n\n"
            "Hotkeys (Desktop):\n"
            "  F11 or RightCtrl+F      Toggle Fullscreen\n"
            "  RightCtrl+B             Toggle Latency Benchmark Overlay on phone\n"
            "  RightCtrl+R             Request immediate HEVC IDR keyframe\n"
            "  RightCtrl+T             Toggle Mouse vs Touchscreen injection mode\n"
            "  RightCtrl+Q             Disconnect & Quit\n",
            prog);
}

int main(int argc, char **argv) {
    exd_config_t cfg = {
        .wait_for_device    = true,
        .fullscreen         = false,
        .vsync              = false,
        .force_sw_decode    = false,
        .touch_mouse        = false,
        .benchmark_on_start = false,
        .verbose            = false,
        .aoa_description    = AOA_STR_DESC_MIRROR,
        .vaapi_device       = NULL,
    };

    static const struct option long_opts[] = {
        { "fullscreen",  no_argument,       NULL, 'f' },
        { "no-wait",     no_argument,       NULL, 'n' },
        { "vsync",       no_argument,       NULL, 's' },
        { "touch-mouse", no_argument,       NULL, 't' },
        { "benchmark",   no_argument,       NULL, 'b' },
        { "vaapi-dev",   required_argument, NULL, 'd' },
        { "sw-decode",   no_argument,       NULL, 1001 },
        { "desc",        required_argument, NULL, 1002 },
        { "verbose",     no_argument,       NULL, 'v' },
        { "help",        no_argument,       NULL, 'h' },
        { NULL,          0,                 NULL, 0 }
    };

    int opt;
    while ((opt = getopt_long(argc, argv, "fnstbd:vh", long_opts, NULL)) != -1) {
        switch (opt) {
            case 'f': cfg.fullscreen = true; break;
            case 'n': cfg.wait_for_device = false; break;
            case 's': cfg.vsync = true; break;
            case 't': cfg.touch_mouse = true; break;
            case 'b': cfg.benchmark_on_start = true; break;
            case 'd': cfg.vaapi_device = optarg; break;
            case 1001: cfg.force_sw_decode = true; break;
            case 1002: cfg.aoa_description = optarg; break;
            case 'v': cfg.verbose = true; break;
            case 'h':
                print_usage(argv[0]);
                return 0;
            default:
                print_usage(argv[0]);
                return 1;
        }
    }

    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);

    libusb_context *usb_ctx = NULL;
    int rc = libusb_init(&usb_ctx);
    if (rc != 0) {
        fprintf(stderr, "[MAIN] libusb_init failed: %s\n", libusb_error_name(rc));
        return 1;
    }

    exd_decoder_t *dec = decoder_create(&cfg);
    if (!dec) {
        libusb_exit(usb_ctx);
        return 1;
    }

    exd_audio_t *aud = audio_create(cfg.verbose);

    exd_input_t *inp = input_create(&cfg);
    if (!inp) {
        audio_destroy(aud);
        decoder_destroy(dec);
        libusb_exit(usb_ctx);
        return 1;
    }

    fprintf(stderr, "[MAIN] Exynos Xclipse USB 2.0 Receiver started (mode: %s)\n",
            cfg.aoa_description);

    while (!atomic_load(&g_quit)) {
        exd_aoa_device_t aoa;
        memset(&aoa, 0, sizeof(aoa));

        decoder_update_title(dec, "Exynos USB Video — Waiting for Samsung Galaxy (USB AOA)...");
        rc = aoa_open_or_switch(usb_ctx, cfg.aoa_description, cfg.verbose, &aoa);
        if (rc != 0) {
            if (!cfg.wait_for_device) {
                fprintf(stderr, "[MAIN] No compatible Samsung/AOA device found. Exiting.\n");
                break;
            }
            /* Keep window responsive while waiting for phone plug-in */
            for (int i = 0; i < 20 && !atomic_load(&g_quit); i++) {
                if (!input_poll(inp)) {
                    atomic_store(&g_quit, true);
                    break;
                }
                sleep_us(25000); /* 25 ms * 20 = 500 ms probe interval */
            }
            continue;
        }

        app_ctx_t app = {
            .dec = dec,
            .aud = aud,
            .stream = NULL,
            .disconnected = false,
            .verbose = cfg.verbose,
        };

        exd_usb_stream_t *stream = usb_stream_start(&aoa, on_usb_packet, on_usb_disconnect,
                                                    &app, cfg.verbose);
        if (!stream) {
            aoa_close(&aoa);
            sleep_us(500000);
            continue;
        }
        app.stream = stream;
        input_bind_session(inp, &aoa, stream, dec);

        fprintf(stderr, "[MAIN] Connected to AOA accessory 0x%04x:0x%04x — awaiting HEVC stream...\n",
                aoa.vid, aoa.pid);
        decoder_update_title(
            dec,
            "Exynos USB Video — USB AOA Connected! Waiting for phone stream..."
        );

        if (cfg.benchmark_on_start) {
            usb_stream_toggle_benchmark(stream, 1);
        }

        /* Ask Android encoder for an instant IDR keyframe right on attach */
        usb_stream_request_idr(stream);

        uint64_t last_hb_ns = exd_now_ns();
        uint64_t last_stat_ns = last_hb_ns;

        while (!atomic_load(&g_quit) &&
               !atomic_load(&app.disconnected) &&
               usb_stream_is_alive(stream)) {
            if (!input_poll(inp)) {
                atomic_store(&g_quit, true);
                break;
            }

            int rendered = decoder_present_latest(dec);

            uint64_t now = exd_now_ns();
            if (now - last_hb_ns >= 1000000000ULL) {
                last_hb_ns = now;
                usb_stream_send_packet(stream, EXD_PKT_HEARTBEAT, EXD_FLAG_NONE,
                                       &now, sizeof(now));
            }

            if (cfg.verbose && (now - last_stat_ns >= 2000000000ULL)) {
                last_stat_ns = now;
                exd_stats_t st;
                decoder_get_stats(dec, &st);
                fprintf(stderr,
                        "[STATS] %ux%u | %.1f fps | rx=%llu dec=%llu disp=%llu skip=%llu | "
                        "dec=%.2fms swap=%.2fms host=%.2fms usb_rtt=%.2fms | %s%s\n",
                        st.width, st.height, st.fps,
                        (unsigned long long)st.frames_received,
                        (unsigned long long)st.frames_decoded,
                        (unsigned long long)st.frames_presented,
                        (unsigned long long)st.frames_superseded,
                        st.avg_decode_ms, st.avg_swap_ms, st.avg_rx_to_present_ms, st.avg_usb_rtt_ms,
                        st.using_hw_decode ? "HW" : "SW",
                        st.using_zero_copy ? "+DMA-BUF" : "");
            }

            if (!rendered) {
                /* Instant event-driven wakeup on either next decoded VA-API frame or HID event */
                decoder_wait_event(dec, 4);
            }
        }

        fprintf(stderr, "[MAIN] Session ended; releasing USB AOA interface...\n");
        input_unbind_session(inp);
        usb_stream_stop(stream);
        audio_reset(aud);
        aoa_close(&aoa);

        if (!cfg.wait_for_device) {
            break;
        }
        sleep_us(300000);
    }

    input_destroy(inp);
    audio_destroy(aud);
    decoder_destroy(dec);
    libusb_exit(usb_ctx);
    return 0;
}
