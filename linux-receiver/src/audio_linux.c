#define _POSIX_C_SOURCE 200809L

#include "receiver.h"

#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <SDL2/SDL.h>

/* Power-of-two ring capacity: 131072 bytes (~341 ms @ 48kHz stereo F32LE) */
#define AUDIO_RING_CAP   131072u
#define AUDIO_RING_MASK  (AUDIO_RING_CAP - 1u)

struct exd_audio {
    bool              verbose;
    bool              sdl_audio_inited;
    SDL_AudioDeviceID dev_id;

    exd_audio_config_t cfg;
    uint32_t           bytes_per_frame;
    uint32_t           prime_bytes;
    uint32_t           target_bytes;
    uint32_t           max_bytes;

    pthread_mutex_t    mtx;
    uint8_t            ring[AUDIO_RING_CAP];
    uint32_t           r_pos;
    uint32_t           w_pos;
    uint32_t           avail;
    bool               primed;
    uint64_t           underruns;
    uint64_t           overruns;
};

static uint32_t align_frame_down(uint32_t bytes, uint32_t bpf) {
    if (bpf == 0) return bytes;
    return (bytes / bpf) * bpf;
}

static void sdl_audio_cb(void *userdata, Uint8 *stream, int len) {
    exd_audio_t *aud = (exd_audio_t *)userdata;
    if (!aud || len <= 0) return;

    uint32_t want = (uint32_t)len;
    pthread_mutex_lock(&aud->mtx);

    if (!aud->primed) {
        if (aud->avail >= aud->prime_bytes) {
            aud->primed = true;
        } else {
            pthread_mutex_unlock(&aud->mtx);
            memset(stream, 0, want);
            return;
        }
    }

    uint32_t take = (aud->avail < want) ? aud->avail : want;
    /* Keep stereo sample-frame alignment strictly intact */
    take = align_frame_down(take, aud->bytes_per_frame);

    if (take > 0) {
        uint32_t first = AUDIO_RING_CAP - aud->r_pos;
        if (first > take) first = take;
        memcpy(stream, aud->ring + aud->r_pos, first);
        if (take > first) {
            memcpy(stream + first, aud->ring, take - first);
        }
        aud->r_pos = (aud->r_pos + take) & AUDIO_RING_MASK;
        aud->avail -= take;
    }

    if (take < want) {
        /* Soft fade-out on the last 16 frames prevents harsh DC-step crack/pop on underrun */
        if (take > 0 && aud->bytes_per_frame > 0) {
            uint32_t frames = take / aud->bytes_per_frame;
            uint32_t fade = (frames < 16u) ? frames : 16u;
            uint32_t start_f = frames - fade;
            if (aud->cfg.format == EXD_AUDIO_FMT_F32LE) {
                float *samples = (float *)stream;
                uint32_t ch = aud->cfg.channels;
                for (uint32_t f = 0; f < fade; f++) {
                    float g = (float)(fade - 1u - f) / (float)fade;
                    for (uint32_t c = 0; c < ch; c++) {
                        samples[(start_f + f) * ch + c] *= g;
                    }
                }
            } else if (aud->cfg.format == EXD_AUDIO_FMT_S16LE) {
                int16_t *samples = (int16_t *)stream;
                uint32_t ch = aud->cfg.channels;
                for (uint32_t f = 0; f < fade; f++) {
                    float g = (float)(fade - 1u - f) / (float)fade;
                    for (uint32_t c = 0; c < ch; c++) {
                        samples[(start_f + f) * ch + c] =
                            (int16_t)((float)samples[(start_f + f) * ch + c] * g);
                    }
                }
            }
        }
        memset(stream + take, 0, want - take);
        aud->underruns++;
        aud->primed = false;
    }

    pthread_mutex_unlock(&aud->mtx);
}

exd_audio_t *audio_create(bool verbose) {
    exd_audio_t *aud = (exd_audio_t *)calloc(1, sizeof(*aud));
    if (!aud) return NULL;

    aud->verbose = verbose;
    pthread_mutex_init(&aud->mtx, NULL);

    if (SDL_InitSubSystem(SDL_INIT_AUDIO) != 0) {
        fprintf(stderr, "[AUDIO] SDL_InitSubSystem(AUDIO) failed: %s (continuing video-only)\n",
                SDL_GetError());
        return aud;
    }
    aud->sdl_audio_inited = true;
    return aud;
}

void audio_destroy(exd_audio_t *aud) {
    if (!aud) return;
    if (aud->dev_id != 0) {
        SDL_PauseAudioDevice(aud->dev_id, 1);
        SDL_CloseAudioDevice(aud->dev_id);
        aud->dev_id = 0;
    }
    if (aud->sdl_audio_inited) {
        SDL_QuitSubSystem(SDL_INIT_AUDIO);
        aud->sdl_audio_inited = false;
    }
    pthread_mutex_destroy(&aud->mtx);
    free(aud);
}

int audio_configure(exd_audio_t *aud, const exd_audio_config_t *acfg) {
    if (!aud || !acfg || !aud->sdl_audio_inited) return -1;
    if (acfg->sample_rate < 8000 || acfg->sample_rate > 192000 ||
        (acfg->channels != 1 && acfg->channels != 2)) {
        fprintf(stderr, "[AUDIO] Ignoring invalid audio config: sr=%u ch=%u fmt=%u\n",
                acfg->sample_rate, acfg->channels, acfg->format);
        return -1;
    }

    SDL_AudioFormat sdl_fmt;
    uint32_t bps_sample;
    const char *fmt_label;
    if (acfg->format == EXD_AUDIO_FMT_F32LE) {
        sdl_fmt = AUDIO_F32LSB;
        bps_sample = 4;
        fmt_label = "32-bit Float LPCM";
    } else if (acfg->format == EXD_AUDIO_FMT_S16LE) {
        sdl_fmt = AUDIO_S16LSB;
        bps_sample = 2;
        fmt_label = "16-bit LPCM";
    } else {
        fprintf(stderr, "[AUDIO] Unsupported LPCM format code: %u\n", acfg->format);
        return -1;
    }

    /* If already open with the exact same format (e.g. IDR config re-send), keep running glitch-free */
    if (aud->dev_id != 0 &&
        aud->cfg.sample_rate == acfg->sample_rate &&
        aud->cfg.channels == acfg->channels &&
        aud->cfg.format == acfg->format) {
        SDL_PauseAudioDevice(aud->dev_id, 0);
        return 0;
    }

    if (aud->dev_id != 0) {
        SDL_PauseAudioDevice(aud->dev_id, 1);
        SDL_CloseAudioDevice(aud->dev_id);
        aud->dev_id = 0;
    }

    uint32_t bpf = (uint32_t)acfg->channels * bps_sample;
    uint32_t bytes_per_sec = acfg->sample_rate * bpf;

    pthread_mutex_lock(&aud->mtx);
    aud->cfg = *acfg;
    aud->bytes_per_frame = bpf;
    /* Glitch-free low-latency profile: prime at 24ms, trim back to 30ms only if queue exceeds 80ms */
    aud->prime_bytes  = align_frame_down((bytes_per_sec * 24u) / 1000u, bpf);
    aud->target_bytes = align_frame_down((bytes_per_sec * 30u) / 1000u, bpf);
    aud->max_bytes    = align_frame_down((bytes_per_sec * 80u) / 1000u, bpf);
    if (aud->max_bytes > AUDIO_RING_CAP / 2u) {
        aud->max_bytes = align_frame_down(AUDIO_RING_CAP / 2u, bpf);
    }
    aud->r_pos = 0;
    aud->w_pos = 0;
    aud->avail = 0;
    aud->primed = false;
    aud->underruns = 0;
    aud->overruns = 0;
    pthread_mutex_unlock(&aud->mtx);

    SDL_AudioSpec want, have;
    memset(&want, 0, sizeof(want));
    want.freq     = (int)acfg->sample_rate;
    want.format   = sdl_fmt;
    want.channels = acfg->channels;
    want.samples  = 256; /* ~5.3 ms hardware period @ 48kHz */
    want.callback = sdl_audio_cb;
    want.userdata = aud;

    /* Zero allowed_changes ensures SDL passes exact bit-perfect format to PipeWire/PulseAudio */
    aud->dev_id = SDL_OpenAudioDevice(NULL, 0, &want, &have, 0);
    if (aud->dev_id == 0) {
        fprintf(stderr, "[AUDIO] SDL_OpenAudioDevice failed: %s\n", SDL_GetError());
        return -1;
    }

    SDL_PauseAudioDevice(aud->dev_id, 0);
    fprintf(stderr, "[AUDIO] Studio Lossless playback ACTIVE: %u Hz %uch %s (%.2f Mbps, driver=%s)\n",
            acfg->sample_rate, acfg->channels, fmt_label,
            (double)acfg->bitrate_bps / 1e6,
            SDL_GetCurrentAudioDriver() ? SDL_GetCurrentAudioDriver() : "unknown");
    return 0;
}

void audio_push_pcm(exd_audio_t *aud, const uint8_t *pcm, size_t len) {
    if (!aud || !pcm || len == 0 || aud->dev_id == 0 || aud->bytes_per_frame == 0) {
        return;
    }

    uint32_t n = align_frame_down((uint32_t)len, aud->bytes_per_frame);
    if (n == 0 || n >= AUDIO_RING_CAP) return;

    pthread_mutex_lock(&aud->mtx);

    /* Anti-drift cap: keep audio locked tight (<40ms) to 120Hz video even over multi-hour sessions */
    if (aud->avail + n > aud->max_bytes) {
        uint32_t desired_avail = (aud->target_bytes > n) ? (aud->target_bytes - n) : 0u;
        desired_avail = align_frame_down(desired_avail, aud->bytes_per_frame);
        if (aud->avail > desired_avail) {
            uint32_t drop = align_frame_down(aud->avail - desired_avail, aud->bytes_per_frame);
            aud->r_pos = (aud->r_pos + drop) & AUDIO_RING_MASK;
            aud->avail -= drop;
            aud->overruns++;
        }
    }

    /* Safety guard against hard ring overflow */
    if (aud->avail + n > AUDIO_RING_CAP) {
        uint32_t drop = align_frame_down((aud->avail + n) - AUDIO_RING_CAP, aud->bytes_per_frame);
        aud->r_pos = (aud->r_pos + drop) & AUDIO_RING_MASK;
        aud->avail -= drop;
    }

    uint32_t first = AUDIO_RING_CAP - aud->w_pos;
    if (first > n) first = n;
    memcpy(aud->ring + aud->w_pos, pcm, first);
    if (n > first) {
        memcpy(aud->ring, pcm + first, n - first);
    }
    aud->w_pos = (aud->w_pos + n) & AUDIO_RING_MASK;
    aud->avail += n;

    pthread_mutex_unlock(&aud->mtx);
}

void audio_reset(exd_audio_t *aud) {
    if (!aud) return;
    if (aud->dev_id != 0) {
        SDL_PauseAudioDevice(aud->dev_id, 1);
    }
    pthread_mutex_lock(&aud->mtx);
    if (aud->verbose && (aud->underruns > 0 || aud->overruns > 0)) {
        fprintf(stderr, "[AUDIO] Session audio drift stats: underruns=%llu overruns=%llu\n",
                (unsigned long long)aud->underruns,
                (unsigned long long)aud->overruns);
    }
    aud->r_pos = 0;
    aud->w_pos = 0;
    aud->avail = 0;
    aud->primed = false;
    aud->underruns = 0;
    aud->overruns = 0;
    pthread_mutex_unlock(&aud->mtx);
}
