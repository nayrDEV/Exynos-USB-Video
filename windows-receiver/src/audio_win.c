#include "win_receiver.h"

#include <mmsystem.h>
#include <mmreg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* 14 pre-prepared 5ms slots = 70ms anti-crackle ceiling (absorbs 120 Mbps IDR bursts) */
#define WIN_AUDIO_SLOTS      14
#define WIN_AUDIO_SLOT_BYTES 8192

/* KSDATAFORMAT_SUBTYPE_IEEE_FLOAT: {00000003-0000-0010-8000-00aa00389b71} */
static const GUID kSubTypeIeeeFloat = {
    0x00000003u, 0x0000u, 0x0010u,
    { 0x80u, 0x00u, 0x00u, 0xAAu, 0x00u, 0x38u, 0x9Bu, 0x71u }
};

typedef struct {
    WAVEHDR  hdr;
    uint8_t  buf[WIN_AUDIO_SLOT_BYTES];
    bool     prepared;
    bool     in_flight;
} win_audio_slot_t;

struct exd_win_audio {
    bool               verbose;
    CRITICAL_SECTION   cs;
    HWAVEOUT           hwo;
    exd_audio_config_t cfg;
    bool               out_is_float;
    bool               convert_f32_to_s16;
    uint32_t           in_bpf;
    int                next_slot;
    win_audio_slot_t   slots[WIN_AUDIO_SLOTS];
};

static void close_device_locked(exd_win_audio_t *aud) {
    if (!aud->hwo) return;

    waveOutReset(aud->hwo);
    for (int i = 0; i < WIN_AUDIO_SLOTS; i++) {
        if (aud->slots[i].prepared) {
            waveOutUnprepareHeader(aud->hwo, &aud->slots[i].hdr, sizeof(WAVEHDR));
            aud->slots[i].prepared = false;
        }
        aud->slots[i].in_flight = false;
    }
    waveOutClose(aud->hwo);
    aud->hwo = NULL;
}

exd_win_audio_t *win_audio_create(bool verbose) {
    exd_win_audio_t *aud = (exd_win_audio_t *)calloc(1, sizeof(*aud));
    if (!aud) return NULL;
    aud->verbose = verbose;
    InitializeCriticalSection(&aud->cs);
    return aud;
}

void win_audio_destroy(exd_win_audio_t *aud) {
    if (!aud) return;
    EnterCriticalSection(&aud->cs);
    close_device_locked(aud);
    LeaveCriticalSection(&aud->cs);
    DeleteCriticalSection(&aud->cs);
    free(aud);
}

int win_audio_configure(exd_win_audio_t *aud, const exd_audio_config_t *acfg) {
    if (!aud || !acfg) return -1;
    if (acfg->sample_rate < 8000 || acfg->sample_rate > 192000 ||
        (acfg->channels != 1 && acfg->channels != 2)) {
        return -1;
    }
    if (acfg->format != EXD_AUDIO_FMT_F32LE && acfg->format != EXD_AUDIO_FMT_S16LE) {
        return -1;
    }

    EnterCriticalSection(&aud->cs);

    /* Keep playing glitch-free if already configured identically (e.g. IDR config re-send) */
    if (aud->hwo != NULL &&
        aud->cfg.sample_rate == acfg->sample_rate &&
        aud->cfg.channels == acfg->channels &&
        aud->cfg.format == acfg->format) {
        LeaveCriticalSection(&aud->cs);
        return 0;
    }

    close_device_locked(aud);

    MMRESULT mr = MMSYSERR_ERROR;
    bool opened_float = false;

    if (acfg->format == EXD_AUDIO_FMT_F32LE) {
        WAVEFORMATEXTENSIBLE wfxe;
        memset(&wfxe, 0, sizeof(wfxe));
        wfxe.Format.wFormatTag      = WAVE_FORMAT_EXTENSIBLE;
        wfxe.Format.nChannels       = acfg->channels;
        wfxe.Format.nSamplesPerSec  = acfg->sample_rate;
        wfxe.Format.wBitsPerSample  = 32;
        wfxe.Format.nBlockAlign     = (WORD)(acfg->channels * 4);
        wfxe.Format.nAvgBytesPerSec = acfg->sample_rate * wfxe.Format.nBlockAlign;
        wfxe.Format.cbSize          = sizeof(WAVEFORMATEXTENSIBLE) - sizeof(WAVEFORMATEX);
        wfxe.Samples.wValidBitsPerSample = 32;
        wfxe.dwChannelMask          = (acfg->channels == 2) ? (SPEAKER_FRONT_LEFT | SPEAKER_FRONT_RIGHT) : SPEAKER_FRONT_CENTER;
        wfxe.SubFormat              = kSubTypeIeeeFloat;

        mr = waveOutOpen(&aud->hwo, WAVE_MAPPER, &wfxe.Format, 0, 0, CALLBACK_NULL);
        if (mr == MMSYSERR_NOERROR) {
            opened_float = true;
        }
    }

    /* Fallback to universal Win7 16-bit PCM if source is S16LE or legacy driver rejected IEEE Float */
    if (mr != MMSYSERR_NOERROR) {
        WAVEFORMATEX wfx;
        memset(&wfx, 0, sizeof(wfx));
        wfx.wFormatTag      = WAVE_FORMAT_PCM;
        wfx.nChannels       = acfg->channels;
        wfx.nSamplesPerSec  = acfg->sample_rate;
        wfx.wBitsPerSample  = 16;
        wfx.nBlockAlign     = (WORD)(acfg->channels * 2);
        wfx.nAvgBytesPerSec = acfg->sample_rate * wfx.nBlockAlign;
        wfx.cbSize          = 0;

        mr = waveOutOpen(&aud->hwo, WAVE_MAPPER, &wfx, 0, 0, CALLBACK_NULL);
        if (mr != MMSYSERR_NOERROR) {
            aud->hwo = NULL;
            LeaveCriticalSection(&aud->cs);
            if (aud->verbose) {
                fprintf(stderr, "[AUDIO] waveOutOpen failed (MMRESULT=%u)\n", (unsigned)mr);
            }
            return -1;
        }
        opened_float = false;
    }

    /* Pre-prepare all 8 ring slots once for zero-allocation low-latency streaming */
    for (int i = 0; i < WIN_AUDIO_SLOTS; i++) {
        memset(&aud->slots[i].hdr, 0, sizeof(WAVEHDR));
        aud->slots[i].hdr.lpData = (LPSTR)aud->slots[i].buf;
        aud->slots[i].hdr.dwBufferLength = WIN_AUDIO_SLOT_BYTES;
        if (waveOutPrepareHeader(aud->hwo, &aud->slots[i].hdr, sizeof(WAVEHDR)) == MMSYSERR_NOERROR) {
            aud->slots[i].prepared = true;
        } else {
            aud->slots[i].prepared = false;
        }
        aud->slots[i].in_flight = false;
    }

    aud->cfg = *acfg;
    aud->out_is_float = opened_float;
    aud->convert_f32_to_s16 = (acfg->format == EXD_AUDIO_FMT_F32LE && !opened_float);
    aud->in_bpf = (uint32_t)acfg->channels * ((acfg->format == EXD_AUDIO_FMT_F32LE) ? 4u : 2u);
    aud->next_slot = 0;

    if (aud->verbose) {
        fprintf(stderr, "[AUDIO] WinMM Studio Lossless ACTIVE: %u Hz %uch %s (%.2f Mbps)\n",
                acfg->sample_rate, acfg->channels,
                opened_float ? "32-bit Float LPCM" : "16-bit LPCM",
                (double)acfg->bitrate_bps / 1e6);
    }

    LeaveCriticalSection(&aud->cs);
    return 0;
}

void win_audio_push_pcm(exd_win_audio_t *aud, const uint8_t *pcm, size_t len) {
    if (!aud || !pcm || len == 0) return;

    EnterCriticalSection(&aud->cs);
    if (!aud->hwo || aud->in_bpf == 0) {
        LeaveCriticalSection(&aud->cs);
        return;
    }

    /* Reclaim any completed slots */
    for (int i = 0; i < WIN_AUDIO_SLOTS; i++) {
        if (aud->slots[i].in_flight && (aud->slots[i].hdr.dwFlags & WHDR_DONE)) {
            aud->slots[i].in_flight = false;
        }
    }

    /* Pick next free prepared slot; if all 8 (~40ms) are in-flight, drop to prevent lag buildup */
    int chosen = -1;
    for (int k = 0; k < WIN_AUDIO_SLOTS; k++) {
        int idx = (aud->next_slot + k) % WIN_AUDIO_SLOTS;
        if (aud->slots[idx].prepared && !aud->slots[idx].in_flight) {
            chosen = idx;
            break;
        }
    }
    if (chosen < 0) {
        LeaveCriticalSection(&aud->cs);
        return;
    }

    win_audio_slot_t *slot = &aud->slots[chosen];
    size_t aligned_in = (len / aud->in_bpf) * aud->in_bpf;
    size_t out_bytes = 0;

    if (aud->convert_f32_to_s16) {
        size_t samples = aligned_in / 4u;
        size_t max_samples = WIN_AUDIO_SLOT_BYTES / 2u;
        if (samples > max_samples) samples = max_samples;
        int16_t *dst = (int16_t *)slot->buf;
        for (size_t i = 0; i < samples; i++) {
            float f;
            memcpy(&f, pcm + i * 4u, sizeof(float));
            if (f > 1.0f) f = 1.0f;
            else if (f < -1.0f) f = -1.0f;
            int32_t s = (int32_t)(f * 32767.0f);
            dst[i] = (int16_t)s;
        }
        out_bytes = samples * 2u;
    } else {
        out_bytes = (aligned_in <= WIN_AUDIO_SLOT_BYTES) ? aligned_in : WIN_AUDIO_SLOT_BYTES;
        memcpy(slot->buf, pcm, out_bytes);
    }

    if (out_bytes > 0) {
        slot->hdr.dwBufferLength = (DWORD)out_bytes;
        slot->in_flight = true;
        if (waveOutWrite(aud->hwo, &slot->hdr, sizeof(WAVEHDR)) != MMSYSERR_NOERROR) {
            slot->in_flight = false;
        } else {
            aud->next_slot = (chosen + 1) % WIN_AUDIO_SLOTS;
        }
    }

    LeaveCriticalSection(&aud->cs);
}

void win_audio_reset(exd_win_audio_t *aud) {
    if (!aud) return;
    EnterCriticalSection(&aud->cs);
    if (aud->hwo) {
        waveOutReset(aud->hwo);
        for (int i = 0; i < WIN_AUDIO_SLOTS; i++) {
            aud->slots[i].in_flight = false;
        }
        aud->next_slot = 0;
    }
    LeaveCriticalSection(&aud->cs);
}

void win_audio_get_label(exd_win_audio_t *aud, char *out_buf, size_t cap) {
    if (!out_buf || cap == 0) return;
    out_buf[0] = '\0';
    if (!aud) return;
    EnterCriticalSection(&aud->cs);
    if (aud->hwo && aud->cfg.sample_rate > 0) {
        snprintf(out_buf, cap, "%ukHz %s",
                 aud->cfg.sample_rate / 1000u,
                 aud->out_is_float ? "F32" : "S16");
    } else {
        snprintf(out_buf, cap, "Standby");
    }
    LeaveCriticalSection(&aud->cs);
}
