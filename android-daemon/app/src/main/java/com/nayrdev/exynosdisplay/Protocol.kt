package com.nayrdev.exynosdisplay

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Exact Kotlin mirror of linux-receiver/include/protocol.h (24-byte LE header).
 */
object Protocol {
    const val MAGIC: Int = 0x58445845 // "EXDX" in LE
    const val VERSION: Byte = 1
    const val HEADER_SIZE: Int = 24
    const val SEQ_OFFSET: Int = 8
    const val VIDEO_CONFIG_SIZE: Int = 16
    const val AUDIO_CONFIG_SIZE: Int = 12
    const val HID_MOUSE_SIZE: Int = 20
    const val HID_KEY_SIZE: Int = 12
    const val MAX_PAYLOAD_SIZE: Int = 4 * 1024 * 1024

    // Phone -> Host (USB Bulk IN)
    const val PKT_VIDEO_CONFIG: Byte = 0x01
    const val PKT_VIDEO_FRAME: Byte = 0x02
    const val PKT_AUDIO_FRAME: Byte = 0x03
    const val PKT_HEARTBEAT_ACK: Byte = 0x04
    const val PKT_AUDIO_CONFIG: Byte = 0x05

    // Audio sample formats (uncompressed lossless LPCM)
    const val AUDIO_FMT_S16LE: Byte = 1
    const val AUDIO_FMT_F32LE: Byte = 2

    // User-selectable Audio Output Routes inside app
    const val AUDIO_ROUTE_AUTO: Int = -1
    const val AUDIO_ROUTE_USB_PC: Int = 0
    const val AUDIO_ROUTE_PHONE: Int = 1
    const val AUDIO_ROUTE_BLUETOOTH: Int = 2

    // User-selectable Display Modes inside app
    const val DISPLAY_MODE_NATIVE: Int = 0
    const val DISPLAY_MODE_16X9: Int = 1
    const val DISPLAY_MODE_AOSP_DESKTOP: Int = 2

    // Host -> Phone (USB Bulk OUT)
    const val PKT_HID_MOUSE: Byte = 0x10
    const val PKT_HID_KEY: Byte = 0x11
    const val PKT_CTRL_IDR_REQ: Byte = 0x20
    const val PKT_CTRL_BENCH: Byte = 0x21
    const val PKT_HEARTBEAT: Byte = 0x22
    const val PKT_CTRL_STOP: Byte = 0x2F

    // Flags
    const val FLAG_NONE: Short = 0
    const val FLAG_KEYFRAME: Short = 1
    const val FLAG_CODEC_CONFIG: Short = 2
    const val FLAG_DISCONTINUITY: Short = 4

    const val CODEC_HEVC: Byte = 1

    // Mouse actions & flags
    const val MOUSE_MOVE: Int = 0
    const val MOUSE_DOWN: Int = 1
    const val MOUSE_UP: Int = 2
    const val MOUSE_SCROLL: Int = 3
    const val MOUSE_HOVER: Int = 4

    const val MOUSE_BTN_LEFT: Int = 1 shl 0
    const val MOUSE_BTN_RIGHT: Int = 1 shl 1
    const val MOUSE_BTN_MIDDLE: Int = 1 shl 2
    const val MOUSE_BTN_BACK: Int = 1 shl 3
    const val MOUSE_BTN_FORWARD: Int = 1 shl 4

    const val MOUSE_FLAG_ABS: Int = 1 shl 0
    const val MOUSE_FLAG_TOUCH: Int = 1 shl 1

    // Key actions
    const val KEY_DOWN: Int = 0
    const val KEY_UP: Int = 1

    fun writeHeader(
        dst: ByteArray,
        offset: Int,
        type: Byte,
        flags: Short,
        seq: Int,
        payloadLen: Int,
        timestampNs: Long
    ) {
        val bb = ByteBuffer.wrap(dst, offset, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(MAGIC)
        bb.put(VERSION)
        bb.put(type)
        bb.putShort(flags)
        bb.putInt(seq)
        bb.putInt(payloadLen)
        bb.putLong(timestampNs)
    }

    /**
     * Patches the 32-bit LE sequence field in-place without allocating a ByteBuffer.
     * Used exclusively by UsbAoaTransport's single writer thread so wire seq is strictly monotonic.
     */
    fun patchSeq(dst: ByteArray, seq: Int, offset: Int = 0) {
        val p = offset + SEQ_OFFSET
        dst[p] = (seq and 0xFF).toByte()
        dst[p + 1] = ((seq ushr 8) and 0xFF).toByte()
        dst[p + 2] = ((seq ushr 16) and 0xFF).toByte()
        dst[p + 3] = ((seq ushr 24) and 0xFF).toByte()
    }

    /**
     * DirectByteBuffer overload (Path A zero-JNI-copy USB TX): writes the 24-byte LE header
     * directly into off-heap memory at position 0 without allocating a wrapper ByteBuffer.
     */
    fun writeHeader(
        dst: ByteBuffer,
        type: Byte,
        flags: Short,
        seq: Int,
        payloadLen: Int,
        timestampNs: Long
    ) {
        dst.order(ByteOrder.LITTLE_ENDIAN)
        dst.putInt(0, MAGIC)
        dst.put(4, VERSION)
        dst.put(5, type)
        dst.putShort(6, flags)
        dst.putInt(SEQ_OFFSET, seq)
        dst.putInt(12, payloadLen)
        dst.putLong(16, timestampNs)
    }

    /**
     * Patches the 32-bit LE sequence number directly in an off-heap DirectByteBuffer.
     */
    fun patchSeq(dst: ByteBuffer, seq: Int) {
        dst.order(ByteOrder.LITTLE_ENDIAN)
        dst.putInt(SEQ_OFFSET, seq)
    }

    /**
     * Fast zero-allocation PCM silence check for LPCM chunks (16-bit or 32-bit IEEE Float).
     * Returns true iff every byte in [0, length) is zero (exact digital silence).
     */
    fun isSilentPcmChunk(buf: ByteArray, length: Int): Boolean {
        var i = 0
        val limit = length.coerceAtMost(buf.size)
        val fastLimit = limit - 7
        while (i < fastLimit) {
            val acc = (buf[i].toInt() or buf[i + 1].toInt() or buf[i + 2].toInt() or buf[i + 3].toInt() or
                buf[i + 4].toInt() or buf[i + 5].toInt() or buf[i + 6].toInt() or buf[i + 7].toInt())
            if (acc != 0) return false
            i += 8
        }
        while (i < limit) {
            if (buf[i].toInt() != 0) return false
            i++
        }
        return true
    }

    fun buildVideoConfigPayload(
        width: Int,
        height: Int,
        fps: Int,
        rotation: Int,
        bitrateBps: Int,
        csd: ByteArray?
    ): ByteArray {
        val csdLen = csd?.size ?: 0
        val out = ByteArray(VIDEO_CONFIG_SIZE + csdLen)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(width)
        bb.putInt(height)
        bb.putShort(fps.toShort())
        bb.put(rotation.toByte())
        bb.put(CODEC_HEVC)
        bb.putInt(bitrateBps)
        if (csd != null && csdLen > 0) {
            System.arraycopy(csd, 0, out, VIDEO_CONFIG_SIZE, csdLen)
        }
        return out
    }

    fun buildAudioConfigPayload(
        sampleRate: Int,
        channels: Int,
        format: Byte,
        frameSamples: Int,
        bitrateBps: Int
    ): ByteArray {
        val out = ByteArray(AUDIO_CONFIG_SIZE)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(sampleRate)
        bb.put(channels.toByte())
        bb.put(format)
        bb.putShort(frameSamples.toShort())
        bb.putInt(bitrateBps)
        return out
    }

    data class PacketHeader(
        val type: Byte,
        val flags: Short,
        val seq: Int,
        val payloadLen: Int,
        val timestampNs: Long
    )

    fun parseHeader(buf: ByteArray, offset: Int = 0): PacketHeader? {
        val bb = ByteBuffer.wrap(buf, offset, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.int
        if (magic != MAGIC) return null
        val version = bb.get()
        if (version != VERSION) return null
        val type = bb.get()
        val flags = bb.short
        val seq = bb.int
        val payloadLen = bb.int
        val ts = bb.long
        if (payloadLen < 0 || payloadLen > MAX_PAYLOAD_SIZE) return null
        return PacketHeader(type, flags, seq, payloadLen, ts)
    }
}
