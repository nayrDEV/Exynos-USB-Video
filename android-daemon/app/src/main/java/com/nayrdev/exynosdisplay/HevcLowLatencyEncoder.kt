package com.nayrdev.exynosdisplay

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Dedicated hardware zero-copy HEVC encoder tuned for Samsung Exynos MFC
 * (`c2.exynos.hevc.encoder`) up to 120 Mbps VBR/CBR over USB 2.0 High-Speed.
 *
 * Anti-compression & anti-slowdown optimizations:
 *   - Default VBR up to 120 Mbps + HEVC High Tier Level 5.1 (zero idle USB traffic, crisp high-motion)
 *   - Hardware QP ceiling clamp (I<=20, P<=22) eliminates blocky macroblocks during scrolling/gaming
 *   - Removes rolling intra-refresh bands (USB Bulk is lossless + instant IDR on seq gap)
 *   - Non-blocking MediaCodec callback: immediately releases output buffers in <0.1ms so
 *     SurfaceFlinger and phone UI/games never stall waiting on USB I/O.
 */
class HevcLowLatencyEncoder(
    private val nativeWidth: Int,
    private val nativeHeight: Int,
    private val fps: Int,
    private val rotation: Int,
    private val bitrateBps: Int,
    private val useVbr: Boolean = true,
    private val onCodecConfig: (width: Int, height: Int, fps: Int, rotation: Int, bitrateBps: Int, csd: ByteArray) -> Unit,
    private val onEncodedFrame: (buf: ByteBuffer, offset: Int, size: Int, isKeyframe: Boolean, timestampNs: Long) -> Unit,
    private val onError: (Throwable) -> Unit
) {
    companion object {
        private const val TAG = "ExynosHevcEnc"
        private const val MIME_HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC
        private const val PREFERRED_EXYNOS_CODEC = "c2.exynos.hevc.encoder"
        const val DEFAULT_BITRATE_BPS = 120_000_000 // Default 120 Mbps VBR (configurable 60..120 Mbps)
    }

    private var codec: MediaCodec? = null
    private var callbackThread: HandlerThread? = null
    private val running = AtomicBoolean(false)

    val framesEncoded = AtomicLong(0L)

    var selectedCodecName: String = PREFERRED_EXYNOS_CODEC
        private set
    var encodedWidth: Int = nativeWidth
        private set
    var encodedHeight: Int = nativeHeight
        private set

    fun start(): Surface {
        val codecInfo = selectExynosHevcCodec()
            ?: throw IllegalStateException("No hardware HEVC encoder found on device")

        selectedCodecName = codecInfo.name

        val caps = codecInfo.getCapabilitiesForType(MIME_HEVC).videoCapabilities
        val wAlign = caps.widthAlignment.coerceAtLeast(2)
        val hAlign = caps.heightAlignment.coerceAtLeast(2)
        encodedWidth = (nativeWidth / wAlign) * wAlign
        encodedHeight = (nativeHeight / hAlign) * hAlign

        val clampedBitrate = bitrateBps.coerceIn(10_000_000, caps.bitrateRange.upper)
        val clampedFps = fps.coerceIn(30, 120)
        val modeLabel = if (useVbr) "VBR" else "CBR"

        Log.i(
            TAG,
            "Configuring $selectedCodecName | native=${nativeWidth}x${nativeHeight} " +
                "enc=${encodedWidth}x${encodedHeight} @ ${clampedFps}Hz | " +
                "${clampedBitrate / 1_000_000} Mbps $modeLabel"
        )

        val mc = MediaCodec.createByCodecName(selectedCodecName)
        val supportedVendor = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            try {
                mc.supportedVendorParameters.toSet().also { params ->
                    if (params.isNotEmpty()) {
                        Log.i(TAG, "Exynos MFC supported vendor params (${params.size})")
                    }
                }
            } catch (_: Throwable) {
                emptySet()
            }
        } else {
            emptySet()
        }
        configureWithFallback(mc, encodedWidth, encodedHeight, clampedFps, clampedBitrate, supportedVendor)

        val thread = HandlerThread("exynos-mfc-enc", Process.THREAD_PRIORITY_MORE_FAVORABLE)
        thread.start()
        callbackThread = thread

        mc.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                // Unused in zero-copy COLOR_FormatSurface mode
            }

            override fun onOutputBufferAvailable(
                codec: MediaCodec,
                index: Int,
                info: MediaCodec.BufferInfo
            ) {
                if (!running.get()) {
                    try {
                        codec.releaseOutputBuffer(index, false)
                    } catch (_: Throwable) {
                    }
                    return
                }

                val captureTsNs = SystemClock.elapsedRealtimeNanos()
                try {
                    val outBuf = codec.getOutputBuffer(index)
                    if (outBuf != null && info.size > 0) {
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                        if (isConfig) {
                            val csd = ByteArray(info.size)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            outBuf.get(csd)
                            codec.releaseOutputBuffer(index, false)
                            onCodecConfig(encodedWidth, encodedHeight, clampedFps, rotation, clampedBitrate, csd)
                        } else {
                            // Non-blocking enqueue into USB TX pool -> release MediaCodec buffer IMMEDIATELY!
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            onEncodedFrame(outBuf, info.offset, info.size, isKey, captureTsNs)
                            codec.releaseOutputBuffer(index, false)
                            framesEncoded.incrementAndGet()
                        }
                    } else {
                        codec.releaseOutputBuffer(index, false)
                    }
                } catch (t: Throwable) {
                    try {
                        codec.releaseOutputBuffer(index, false)
                    } catch (_: Throwable) {
                    }
                    if (running.get()) {
                        onError(t)
                    }
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.e(TAG, "Exynos MFC MediaCodec error: ${e.diagnosticInfo}", e)
                if (running.get()) {
                    onError(e)
                }
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                Log.i(TAG, "Encoder output format changed: $format")
                val csd0 = format.getByteBuffer("csd-0")
                if (csd0 != null && csd0.remaining() > 0) {
                    val dup = csd0.duplicate()
                    val csd = ByteArray(dup.remaining())
                    dup.get(csd)
                    onCodecConfig(encodedWidth, encodedHeight, clampedFps, rotation, clampedBitrate, csd)
                }
            }
        }, Handler(thread.looper))

        val inputSurface = mc.createInputSurface()
        codec = mc
        running.set(true)
        mc.start()
        return inputSurface
    }

    private fun buildFormat(
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        enableQpClamp: Boolean,
        enableHighTierProfile: Boolean,
        enableExynosVendorLl: Boolean,
        supportedVendorParams: Set<String>
    ): MediaFormat {
        val rcMode = if (useVbr) {
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        } else {
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        }

        return MediaFormat.createVideoFormat(MIME_HEVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_BITRATE_MODE, rcMode)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            // Match MFC operating rate to target fps (avoids unnecessary 240Hz thermal/TDP draw during emulators)
            setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
            // Long GOP (5s): USB 2.0 Bulk is lossless and receiver triggers instant IDR on any gap
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)

            // Mandatory ultra-low-latency keys: zero B-frames & zero reordering
            setInteger(MediaFormat.KEY_LATENCY, 0)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)

            // Safety fallback repeat (100 ms); primary exact 120/60 Hz CFR pacing is driven by SurfaceControl pacer
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            setInteger("prepend-sps-pps-to-idr-frames", 1)

            if (enableHighTierProfile) {
                // Unlock full 120 Mbps Exynos MFC budget via Main Profile / High Tier Level 5.1
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel51)
            }

            if (enableQpClamp) {
                // Clamp max QP so MFC never degrades to blocky compression during fast motion/scrolling
                setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, 10)
                setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 20)
                setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, 10)
                setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 22)
            }

            if (enableExynosVendorLl && supportedVendorParams.isNotEmpty()) {
                // Hardware-verified Samsung Exynos MFC Codec2 low-latency extensions
                // (NOTE: Do NOT set llwfd-mode=1; it switches MFC to HevcWFDEnc HWC writeback mode
                //  and stalls standard COLOR_FormatSurface input with 0 frames!)
                // - disable-dfr=1: prevents MFC internal dynamic frame-rate downscaling
                // - ref-pframes=1: single reference P-frame minimizes DPB RAM bandwidth & latency
                // - weighted-prediction=0: skips weighted-pred pass for faster per-frame MFC encode
                if ("vendor.sec-ext-enc-disable-dfr.disable.value" in supportedVendorParams) {
                    setInteger("vendor.sec-ext-enc-disable-dfr.disable.value", 1)
                }
                if ("vendor.sec-ext-enc-ref-pframes.number.value" in supportedVendorParams) {
                    setInteger("vendor.sec-ext-enc-ref-pframes.number.value", 1)
                }
                if ("vendor.sec-enc-output.weighted-prediction.value" in supportedVendorParams) {
                    setInteger("vendor.sec-enc-output.weighted-prediction.value", 0)
                }
            }
        }
    }

    private fun configureWithFallback(
        mc: MediaCodec,
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        supportedVendorParams: Set<String>
    ) {
        data class Attempt(
            val qpClamp: Boolean,
            val highTier: Boolean,
            val vendorLl: Boolean,
            val label: String
        )
        val attempts = listOf(
            Attempt(true, true, true, "Full Exynos MFC Sharp Ultra-Low-Latency (HighTier 5.1 + QP<=22 + 1-Ref/No-DFR)"),
            Attempt(true, true, false, "Full Exynos MFC Sharp Low-Latency (HighTier 5.1 + QP<=22)"),
            Attempt(false, true, false, "Exynos MFC HighTier 5.1 Low-Latency"),
            Attempt(false, false, false, "Minimal Exynos MFC Low-Latency (zero B-frames)")
        )

        var lastErr: Throwable? = null
        for (a in attempts) {
            try {
                val fmt = buildFormat(width, height, fps, bitrate, a.qpClamp, a.highTier, a.vendorLl, supportedVendorParams)
                mc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                Log.i(TAG, "Encoder profile active: ${a.label}")
                return
            } catch (t: Throwable) {
                Log.w(TAG, "Encoder profile '${a.label}' rejected (${t.message}), trying fallback...")
                mc.reset()
                lastErr = t
            }
        }
        throw IllegalStateException("Failed to configure $selectedCodecName", lastErr)
    }

    fun requestSyncFrame() {
        val mc = codec ?: return
        if (!running.get()) return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            mc.setParameters(params)
            Log.d(TAG, "Triggered instant HEVC IDR sync frame")
        } catch (t: Throwable) {
            Log.w(TAG, "requestSyncFrame warning: ${t.message}")
        }
    }

    fun stop() {
        running.set(false)
        codec?.let { mc ->
            try {
                mc.signalEndOfInputStream()
            } catch (_: Throwable) {
            }
            try {
                mc.stop()
            } catch (_: Throwable) {
            }
            try {
                mc.release()
            } catch (_: Throwable) {
            }
        }
        codec = null
        callbackThread?.quitSafely()
        callbackThread = null
    }

    private fun selectExynosHevcCodec(): MediaCodecInfo? {
        val all = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        all.firstOrNull { info ->
            info.isEncoder && info.name.equals(PREFERRED_EXYNOS_CODEC, ignoreCase = true)
        }?.let { return it }

        all.firstOrNull { info ->
            info.isEncoder &&
                info.name.contains("exynos", ignoreCase = true) &&
                info.supportedTypes.any { it.equals(MIME_HEVC, ignoreCase = true) }
        }?.let { return it }

        return all.firstOrNull { info ->
            info.isEncoder &&
                info.isHardwareAccelerated &&
                info.supportedTypes.any { it.equals(MIME_HEVC, ignoreCase = true) }
        }
    }
}
